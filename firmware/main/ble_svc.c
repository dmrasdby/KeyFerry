/* KeyFerry NimBLE GATT server —— 契约 §2 的 8 个 128-bit UUID 特征全量实现。
 *
 * 本文件是真实实现（非骨架）：
 *   - nimble_port_init → ble_hs_cfg 回调 → GAP/GATT 服务 → ble_gatts_count_cfg
 *     → ble_gatts_add_svcs → ble_store_config_init → nimble_port_freertos_init(host_task)
 *   - on_sync 里设地址、GAP 广播字段、ble_gap_adv_start（无限广播）
 *   - 连接后 2M PHY（不支持回 1M）+ DLE 251；MTU 517 由 sdkconfig.defaults 配置
 *   - STATUS / LOG 特征真 Notify（ble_gatts_notify_custom + ble_hs_mbuf_from_flat）
 *   - TEXT / MACRO / CMD / CFG / WIFI / OTA 写回调经统一 access_cb 分派
 *   - 断连自动重广播 + 指数退避（100ms → 200 → … → 8s 封顶），连接成功重置
 *
 * 🔴 红线：日志只走 logbuf_append 的白名单字段；wifi_pass / token 不打印、不回读、
 *    不进任何 ESP_LOG；正文只经 transport，绝不落到日志或串口。
 *    未使用任何内部符号（不引用 ble_gatts_register_svcs）。 */

#include "ble_svc.h"
#include "protocol.h"
#include "event_codes.h"
#include "logbuf.h"
#include "transport.h"
#include "cfg.h"
#include "keyseq.h"
#include "macro.h"
#include "usb_device.h"
#include "ota.h"
#include "script_link.h"
#include "boot_loader.h"
#include "wifi_sta.h"

#include <string.h>
#include <stdio.h>
#include <stdlib.h>

#ifndef KEYFERRY_HOST_TEST

#include "nimble/nimble_port.h"
#include "nimble/nimble_port_freertos.h"
#include "host/ble_hs.h"
#include "host/ble_hs_id.h"
#include "host/ble_hs_mbuf.h"
#include "host/ble_gap.h"
#include "host/ble_gatt.h"
#include "host/ble_uuid.h"
#include "host/ble_store.h"
#include "host/ble_sm.h"          /* ble_sm_inject_io / BLE_SM_IOACT_* */
#include "host/util/util.h"
#include "services/gap/ble_svc_gap.h"
#include "services/gatt/ble_svc_gatt.h"
#include "store/config/ble_store_config.h"
#include "cJSON.h"
#include "esp_log.h"
#include "esp_system.h"
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"

/* ble_store_config_init 由 NimBLE store/config 组件提供，但公开头文件未声明；
 * 与 ESP-IDF 官方 NimBLE_GATT_Server 示例同样以前置声明引入。 */
void ble_store_config_init(void);

#ifndef BLE_ERR_REM_USER_CONN_TERM
#define BLE_ERR_REM_USER_CONN_TERM 0x13
#endif

static const char *TAG = "kf_ble";

static int gap_event_cb(struct ble_gap_event *ev, void *arg);

/* 单次 GATT 写上限：内容帧 4096 + 7 字节头 + JSON 余量。
 * 用静态缓冲而非栈：NimBLE host task 栈有限，4KB 局部数组会挤爆。 */
#define KF_WR_BUF_CAP (KF_CONTENT_MAX_LEN_DEFAULT + KF_FRAME_HEADER_SIZE + 256u)
#define KF_LOG_CHUNK  180u
#define KF_CONN_NONE  0xFFFFu
#define KF_KEY_MAX    65
#define KF_BACKOFF_MIN_MS 100u
#define KF_BACKOFF_MAX_MS 8000u

static uint8_t  s_wr_buf[KF_WR_BUF_CAP];
static char     s_log_buf[2048];

static bool     s_started;
static bool     s_host_started;
static bool     s_connected;
/* 🔴 必须 volatile：handle_cmd 写、kf_ble_on_write 读，中间隔着多次函数调用。
 *    非 volatile 时编译器可能把读结果缓存在寄存器里，表现为「STATUS 显示 authed=true，
 *    但写 TEXT 仍被判未认证」（2026-12-12 实测踩到）。 */
static volatile bool s_authed = false;   /* 本次连接是否已通过访问密钥 */
static uint16_t s_conn_handle = KF_CONN_NONE;
static uint8_t  s_own_addr_type;
static uint32_t s_backoff_ms = KF_BACKOFF_MIN_MS;
static TaskHandle_t s_adv_task;
static TaskHandle_t s_wd_task;
/* 最近一次连接状态变化的 tick，广播看门狗用它做冷却判断 */
static volatile TickType_t s_last_conn_change_tick;

/* 8 个特征 + 服务的值句柄，由 ble_gatts_add_svcs 注册时自动回填。
 * 下标直接用 KF_CHR_* 常量（0 为服务 UUID，不占用）。 */
static uint16_t s_val[9];

/* ---- UUID：全部用 protocol.h 的 KF_UUID128_LE(mid) 生成小端 16 字节 ---- */
#define KF_UUID_DEF(var, mid) \
    static const ble_uuid128_t var = { \
        .u = { .type = BLE_UUID_TYPE_128 }, \
        .value = KF_UUID128_LE(mid), \
    }

KF_UUID_DEF(s_uuid_service, KF_CHR_SERVICE);
KF_UUID_DEF(s_uuid_text,    KF_CHR_TEXT);
KF_UUID_DEF(s_uuid_macro,   KF_CHR_MACRO);
KF_UUID_DEF(s_uuid_cmd,     KF_CHR_CMD);
KF_UUID_DEF(s_uuid_status,  KF_CHR_STATUS);
KF_UUID_DEF(s_uuid_cfg,     KF_CHR_CFG);
KF_UUID_DEF(s_uuid_wifi,    KF_CHR_WIFI);
KF_UUID_DEF(s_uuid_log,     KF_CHR_LOG);
KF_UUID_DEF(s_uuid_ota,     KF_CHR_OTA);

/* ---------------- STATUS / LOG 生成 ---------------- */

/* 设备当前 IPv4（热点链路下由 DHCP 分配；未连上时为 "0.0.0.0"）。
 * 放在 STATUS 里是为了让 PC/App 不用 mDNS 就能找到设备做 WiFi 烧录。 */
static void status_ip(char *out, size_t cap)
{
    snprintf(out, cap, "0.0.0.0");
#ifndef KEYFERRY_HOST_TEST
    if (wifi_sta_is_up()) {
        wifi_sta_get_ip(out, cap);
    }
#endif
}

static size_t build_status(char *out, size_t cap)
{
    char mode[8] = KF_DEFAULT_MODE;
    char profile[8] = KF_DEFAULT_PROFILE;
    char link[16] = KF_DEFAULT_LINK;
    char ip[16];
    cfg_get_str(KF_CFG_MODE, mode, sizeof(mode), KF_DEFAULT_MODE);
    cfg_get_str(KF_CFG_PROFILE, profile, sizeof(profile), KF_DEFAULT_PROFILE);
    cfg_get_str(KF_CFG_LINK, link, sizeof(link), KF_DEFAULT_LINK);
    status_ip(ip, sizeof(ip));
    uint8_t usb = usb_device_get_usb_state();
    const char *usb_s = usb == KF_USB_ACTIVE ? KF_USB_ACTIVE_STR
                      : usb == KF_USB_SUSPEND ? KF_USB_SUSPEND_STR
                      : usb == KF_USB_DETACHED ? KF_USB_DETACHED_STR : KF_USB_ENUM_STR;
    uint32_t seq = transport_ready_seq();
    /* locked：设备是否设了访问密钥；authed：本次连接是否已通过认证。
     * App 用它们区分「真的能用」和「只是连上了但被锁」。 */
    char ck[KF_KEY_MAX];
    cfg_get_str(KF_CFG_CTRL_KEY, ck, sizeof(ck), "");
    bool locked = (ck[0] != '\0');
    memset(ck, 0, sizeof(ck));
    return (size_t)snprintf(out, cap,
        "{\"usb\":\"%s\",\"ready\":%u,\"link\":\"%s\",\"mode\":\"%s\","
        "\"profile\":\"%s\",\"err\":0,\"rssi\":0,\"fw\":\"%s\","
        "\"seq\":%u,\"busy\":%s,\"uptime_ms\":0,\"ip\":\"%s\","
        "\"locked\":%s,\"authed\":%s}",
        usb_s, (unsigned)(transport_is_ready() ? seq : 0), link, mode, profile,
        KF_FW_VERSION, (unsigned)seq, keyseq_is_busy() ? "true" : "false", ip,
        locked ? "true" : "false", s_authed ? "true" : "false");
}

/* 把一段数据作为指定特征的 Notify 真发出去。om 由 NimBLE 消耗，绝不重复释放。 */
static int notify_bytes(uint8_t chr, const void *data, size_t n)
{
    if (!s_started || !s_connected || s_conn_handle == KF_CONN_NONE ||
        !data || n == 0 || chr >= 9 || s_val[chr] == 0) {
        return -1;
    }
    struct os_mbuf *om = ble_hs_mbuf_from_flat(data, (uint16_t)n);
    if (!om) { return -2; }
    return ble_gatts_notify_custom(s_conn_handle, s_val[chr], om);
}

void ble_svc_notify_status(void)
{
    if (!s_started || !s_connected) { return; }
    char json[256];
    size_t n = build_status(json, sizeof(json));
    if (n == 0 || n >= sizeof(json)) { return; }
    int rc = notify_bytes(KF_CHR_STATUS, json, n);
    if (rc != 0) {
        /* 只记白名单字段：状态码与长度，绝不记正文 */
        logbuf_append(KF_LV_W, KF_EVT_LINK_FAILED, KF_LINK_BLE,
                      0, (uint32_t)n, 0, rc, 0);
    }
}

int ble_svc_notify_log_chunk(const char *data, size_t n)
{
    if (!data || n == 0 || n > KF_LOG_CHUNK) { return -1; }
    return notify_bytes(KF_CHR_LOG, data, n);
}

/* CMD log_since / HTTP 之外的日志导出：按 MTU 分片从 LOG 特征 Notify 下发。 */
static int push_log_since(uint32_t since_ts)
{
    size_t total = logbuf_export_since(since_ts, s_log_buf, sizeof(s_log_buf));
    size_t off = 0;
    while (off < total) {
        char chunk[KF_LOG_CHUNK];
        size_t n = logbuf_ble_chunk(s_log_buf, total, off, chunk, sizeof(chunk));
        if (n == 0) { break; }
        if (ble_svc_notify_log_chunk(chunk, n) != 0) { break; }
        off += n;
    }
    logbuf_append(KF_LV_I, KF_EVT_LOG_EXPORT, KF_LINK_BLE,
                  0, (uint32_t)total, 0, 0, 0);
    return 0;
}

bool ble_svc_is_connected(void) { return s_connected; }

/* ---------------- 配置写入：CMD set / CFG 特征共用 ---------------- */

static int value_to_u32(const cJSON *v, uint32_t *out)
{
    if (!v || !out) { return -1; }
    if (cJSON_IsNumber(v)) { *out = (uint32_t)v->valuedouble; return 0; }
    if (cJSON_IsBool(v))   { *out = cJSON_IsTrue(v) ? 1u : 0u; return 0; }
    if (cJSON_IsString(v) && v->valuestring) {
        *out = (uint32_t)strtoul(v->valuestring, NULL, 10);
        return 0;
    }
    return -1;
}

static int value_to_str(const cJSON *v, char *out, size_t cap)
{
    if (!v || !out || cap == 0) { return -1; }
    if (cJSON_IsString(v) && v->valuestring) {
        snprintf(out, cap, "%s", v->valuestring);
        return 0;
    }
    if (cJSON_IsNumber(v)) { snprintf(out, cap, "%u", (unsigned)v->valuedouble); return 0; }
    if (cJSON_IsBool(v))  { snprintf(out, cap, "%s", cJSON_IsTrue(v) ? "true" : "false"); return 0; }
    return -1;
}

/* 应用一条设置。🔴 wifi_ssid / wifi_pass / token 只走 WIFI 配网与自动生成流程，
 * 明确拒绝从 CMD/CFG 写入，且全程不打印、不记日志。 */
static int cfg_apply(const char *key, const cJSON *v)
{
    if (!key || !v) { return -1; }
    if (strcmp(key, KF_CFG_WIFI_SSID) == 0 ||
        strcmp(key, KF_CFG_WIFI_PASS) == 0 ||
        strcmp(key, KF_CFG_TOKEN) == 0) {
        return -1;
    }

    /* link 单选互斥：切到热点由 app_main 的 kf_switch_link 停 BLE、启 STA */
    if (strcmp(key, KF_CFG_LINK) == 0) {
        char s[16];
        if (value_to_str(v, s, sizeof(s)) != 0) { return -1; }
        kf_switch_link(strcmp(s, KF_LINK_STR_HOTSPOT) == 0
                       ? KF_LINK_HOTSPOT : KF_LINK_BLE);
        return 0;
    }

    /* 布尔键 */
    if (strcmp(key, KF_CFG_MOUSE_FALLBACK) == 0 ||
        strcmp(key, KF_CFG_CODED_PHY) == 0) {
        uint32_t u = 0;
        if (value_to_u32(v, &u) != 0) { return -1; }
        return cfg_set_bool(key, u != 0u);
    }

    /* 数值键 */
    if (strcmp(key, KF_CFG_KEY_DELAY) == 0 ||
        strcmp(key, KF_CFG_READY_DELAY) == 0 ||
        strcmp(key, KF_CFG_CLOSE_DELAY) == 0 ||
        strcmp(key, KF_CFG_MAX_LEN) == 0 ||
        strcmp(key, KF_CFG_MOUSE_X) == 0 ||
        strcmp(key, KF_CFG_MOUSE_Y) == 0 ||
        strcmp(key, KF_CFG_LED) == 0 ||
        strcmp(key, KF_CFG_SPECIAL_DELAY) == 0 ||
        strcmp(key, KF_CFG_TX_POWER) == 0) {
        uint32_t u = 0;
        if (value_to_u32(v, &u) != 0) { return -1; }
        return cfg_set_u32(key, u);
    }

    /* 字符串键（mode / profile / keyseq_tpl / keymap）
     * 🔴 缓冲区必须放 static：NimBLE host 任务栈只有 CONFIG_BT_NIMBLE_HOST_TASK_STACK_SIZE
     *    = 4096 字节，这里若用 4112 字节的栈数组会直接爆栈 → 写入 CFG 时设备断连重启。
     *    改用 static 后不占任务栈；写入只在 GATT 写回调里发生，天然串行，无需加锁。 */
    static char s_strbuf[KF_CONTENT_MAX_LEN_DEFAULT + 16];
    if (value_to_str(v, s_strbuf, sizeof(s_strbuf)) != 0) { return -1; }
    return cfg_set_str(key, s_strbuf);
}

/* 连局域网 + 开 /api/ota 的任务。BLE 保持运行，方便 PC 从 STATUS 读 IP。 */
static char s_lan_ssid[64];
static char s_lan_pass[64];

static void ota_lan_task(void *arg)
{
    (void)arg;
    int rc = wifi_sta_start_lan_ota(s_lan_ssid, s_lan_pass);
    /* 凭据用完立刻清掉，不在内存里留副本 */
    memset(s_lan_pass, 0, sizeof(s_lan_pass));
    if (rc != 0) {
        logbuf_append(KF_LV_E, KF_EVT_OTA_FAIL, KF_LINK_HOTSPOT,
                      0, 0, 0, rc, 0);
    }
    vTaskDelete(NULL);
}

/* JSON 嵌套深度预检（2026-12-10 新增，防 cJSON 递归爆栈）。
 *
 * 🔴 为什么需要：
 *    ESP-IDF 内置 cJSON 是递归下降解析器，深度上限 CJSON_NESTING_LIMIT
 *    默认 1000。而这里的解析全部跑在 NimBLE host 任务里，栈只有 4096 字节
 *    （CONFIG_BT_NIMBLE_HOST_TASK_STACK_SIZE）。约 60~100 层嵌套
 *    （不到 200 字节载荷）就能击穿 4KB 栈 → 设备重启，且崩在协议栈任务里
 *    极难定位。手机（或任何近场设备）发一条 {"c":"[[[[[[..."} 即可触发。
 *
 *    本项目的 4 个 JSON 特征（CMD / MACRO / CFG / WIFI）按契约 §4/§5
 *    全是扁平对象，1 层就够；这里给 8 层余量。
 *
 *    这道预检是纯扫描、不递归、O(n)，一定生效；
 *    CMakeLists.txt 里的 CJSON_NESTING_LIMIT=8 是第二道保险
 *    （能否生效取决于 IDF 版本对 json 组件 target 的暴露方式）。
 *
 *    返回 true = 深度可接受。 */
#define KF_JSON_MAX_DEPTH 8

static bool kf_json_depth_ok(const char *json, size_t n)
{
    if (!json) { return false; }
    int depth = 0;
    bool in_str = false;
    bool esc = false;
    for (size_t i = 0; i < n && json[i]; ++i) {
        char c = json[i];
        if (in_str) {
            if (esc) { esc = false; }
            else if (c == '\\') { esc = true; }
            else if (c == '"') { in_str = false; }
            continue;
        }
        if (c == '"') { in_str = true; }
        else if (c == '{' || c == '[') {
            if (++depth > KF_JSON_MAX_DEPTH) { return false; }
        } else if (c == '}' || c == ']') {
            if (--depth < 0) { return false; }   /* 括号不配对 */
        }
    }
    return true;
}

static cJSON *parse_json(const char *json, size_t n)
{
    if (!json) { return NULL; }
    /* 🔴 先做深度预检，超限直接拒绝，不进递归解析器 */
    if (!kf_json_depth_ok(json, n)) {
        logbuf_append(KF_LV_W, KF_EVT_LINK_FAILED, KF_LINK_BLE,
                      0, (uint32_t)n, 0, KF_ERR_ENCODING, 0x1DE);
        return NULL;
    }
    /* 按长度解析（cJSON 1.7.19+），不依赖调用方补 NUL */
    return cJSON_ParseWithLength(json, n);
}

/* ---------------- CMD：cJSON 解析 {"c","k","v"} ---------------- */

static int handle_cmd(const char *json, size_t n)
{
    cJSON *root = parse_json(json, n);
    if (!root) { return -1; }
    const cJSON *jc = cJSON_GetObjectItemCaseSensitive(root, KF_CMD_KEY_C);
    const cJSON *jk = cJSON_GetObjectItemCaseSensitive(root, KF_CMD_KEY_K);
    const cJSON *jv = cJSON_GetObjectItemCaseSensitive(root, KF_CMD_KEY_V);
    const char *cmd = cJSON_GetStringValue(jc);
    int rc = -1;

    if (cmd) {
        bool is_authcmd = (strcmp(cmd, KF_CMD_AUTH) == 0) ||
                          (strcmp(cmd, KF_CMD_SETKEY) == 0) ||
                          (strcmp(cmd, KF_CMD_DELKEY) == 0);
        if (!is_authcmd) {
            char kb[KF_KEY_MAX]; cfg_get_str(KF_CFG_CTRL_KEY, kb, sizeof kb, "");
            if (kb[0] != '\0' && !s_authed) { cJSON_Delete(root); return -2; }
        }
        if (strcmp(cmd, KF_CMD_AUTH) == 0) {
            const char *kk = cJSON_GetStringValue(jk);
            char kb[KF_KEY_MAX]; cfg_get_str(KF_CFG_CTRL_KEY, kb, sizeof kb, "");
            if (kb[0] == '\0') { s_authed = true; rc = 0; }
            else if (kk && strcmp(kk, kb) == 0) { s_authed = true; rc = 0; }
            else { s_authed = false; rc = -3; }
        } else if (strcmp(cmd, KF_CMD_SETKEY) == 0) {
            const char *nk = cJSON_GetStringValue(jk);
            char kb[KF_KEY_MAX]; cfg_get_str(KF_CFG_CTRL_KEY, kb, sizeof kb, "");
            bool aok = (kb[0] == '\0') || s_authed;
            if (!aok || !nk || nk[0] == '\0' || strlen(nk) >= KF_KEY_MAX) { rc = -4; }
            else { cfg_set_str(KF_CFG_CTRL_KEY, nk); s_authed = true; rc = 0; }
        } else if (strcmp(cmd, KF_CMD_DELKEY) == 0) {
            char kb[KF_KEY_MAX]; cfg_get_str(KF_CFG_CTRL_KEY, kb, sizeof kb, "");
            bool aok = (kb[0] == '\0') || s_authed;
            if (!aok) { rc = -4; } else { cfg_set_str(KF_CFG_CTRL_KEY, ""); s_authed = true; rc = 0; }
        } else if (strcmp(cmd, KF_CMD_WIFI_EN) == 0) {
            const char *vv = cJSON_GetStringValue(jv);
            bool on = vv && (strcmp(vv, "1") == 0 || strcmp(vv, "true") == 0);
            cfg_set_str(KF_CFG_WIFI_EN, on ? "1" : "0");
            if (on) { (void)wifi_sta_start_always_on(); } else { wifi_sta_stop(); }
            rc = 0;
        } else if (strcmp(cmd, KF_CMD_GO) == 0) {
            rc = keyseq_go();
        } else if (strcmp(cmd, KF_CMD_CANCEL) == 0) {
            keyseq_cancel(); rc = 0;
        } else if (strcmp(cmd, KF_CMD_CLEAR_CLIP) == 0) {
            keyseq_send_ascii(KF_CLEAR_CLIP_CMD, strlen(KF_CLEAR_CLIP_CMD)); rc = 0;
        } else if (strcmp(cmd, KF_CMD_MOUSE) == 0) {
            const cJSON *jx = cJSON_GetObjectItemCaseSensitive(root, KF_CMD_KEY_X);
            const cJSON *jy = cJSON_GetObjectItemCaseSensitive(root, KF_CMD_KEY_Y);
            uint32_t x = 0, y = 0;
            value_to_u32(jx, &x); value_to_u32(jy, &y);
            rc = usb_device_send_mouse((int16_t)x, (int16_t)y, 0);
        } else if (strcmp(cmd, KF_CMD_SET) == 0) {
            const char *k = cJSON_GetStringValue(jk);
            if (k) {
                rc = cfg_apply(k, jv);
                logbuf_append(KF_LV_I, KF_EVT_CFG_CHANGED, KF_LINK_BLE,
                              0, 0, 0, rc, 0);
            }
        } else if (strcmp(cmd, KF_CMD_GET_CFG) == 0) {
            ble_svc_notify_status(); rc = 0;
        } else if (strcmp(cmd, KF_CMD_OTA_BEGIN) == 0) {
            const cJSON *js = cJSON_GetObjectItemCaseSensitive(root, KF_CMD_KEY_SIZE);
            uint32_t size = 0;
            if (!js || value_to_u32(js, &size) != 0) { value_to_u32(jv, &size); }
            /* 🔴 ota_begin 现在有返回值：-1 = 失败（含「另一路正在刷写」）。
             * 原来忽略返回值恒报 rc=0，App 会以为开始成功，接着发数据全被丢弃。 */
            rc = ota_begin(size);
        } else if (strcmp(cmd, KF_CMD_OTA_COMMIT) == 0) {
            rc = ota_commit();
            /* 🔴 提交成功后必须重启，否则新固件不生效（切了 boot 分区却还在跑旧固件）。
             * 先给 400ms 让 CMD 响应/BLE 回包先发出去，再重启。 */
            if (rc == 0) {
                vTaskDelay(pdMS_TO_TICKS(400));
                esp_restart();
            }
        } else if (strcmp(cmd, KF_CMD_OTA_ABORT) == 0) {
            /* 失败/取消时释放 OTA 句柄与互斥锁，避免下次永远报忙 */
            ota_abort(); rc = 0;
        } else if (strcmp(cmd, KF_CMD_OTA_ROLLBACK) == 0) {
            rc = ota_rollback();
        } else if (strcmp(cmd, KF_CMD_LOG_SINCE) == 0) {
            const cJSON *jt = cJSON_GetObjectItemCaseSensitive(root, KF_CMD_KEY_TS);
            uint32_t ts = 0;
            if (!jt || value_to_u32(jt, &ts) != 0) { value_to_u32(jv, &ts); }
            rc = push_log_since(ts);
        } else if (strcmp(cmd, KF_CMD_OTA_LAN) == 0) {
            /* 连局域网 + 开 /api/ota：PC 原地不动直接 POST，不切 Wi-Fi。
             * 用独立任务起（WiFi 初始化耗时），不阻塞 GATT 回调。 */
            const cJSON *js = cJSON_GetObjectItemCaseSensitive(root, "ssid");
            const cJSON *jp = cJSON_GetObjectItemCaseSensitive(root, "pass");
            const char *ssid = cJSON_GetStringValue(js);
            const char *pass = cJSON_GetStringValue(jp);
            if (ssid && ssid[0]) {
                /* 拷到 static 再交给任务：cJSON 树在本函数返回后就被释放 */
                snprintf(s_lan_ssid, sizeof(s_lan_ssid), "%s", ssid);
                snprintf(s_lan_pass, sizeof(s_lan_pass), "%s", pass ? pass : "");
                rc = 0;
                xTaskCreate(ota_lan_task, "kf_ota_lan", 4096, NULL, 4, NULL);
            }
        } else if (strcmp(cmd, KF_CMD_SCRIPT) == 0) {
            /* 脚本模式：把当前 READY 的 UTF-8 载荷按 {特殊键} 拆分后
             * 文本段转发 CDC（PC 粘贴）、特殊键段用 HID 直发。放到任务里跑，不阻塞 GATT。 */
            rc = script_run();
        } else if (strcmp(cmd, KF_CMD_USB_MODE) == 0) {
            /* 运行时切换 USB 配置：{"c":"usb_mode","v":"msc"} / {"v":"cdc"} */
            const cJSON *jum = cJSON_GetObjectItemCaseSensitive(root, KF_CMD_KEY_V);
            const char *vum = cJSON_GetStringValue(jum);
            usb_device_switch_usb(vum && strcmp(vum, "msc") == 0);
            rc = 0;
        } else if (strcmp(cmd, KF_CMD_BOOTLOADER) == 0) {
            /* 远程进下载模式：解决「固件占用 USB PHY 后 COM 口消失、每次烧录都要
             * 手动按 BOOT+RST」的问题。收到即回一条日志再重启，主机侧 1-2 秒后
             * 就能看到 USB-Serial-JTAG 的 COM 口，直接 esptool 烧录即可。
             * 🔴 不放进 App 的常规 UI，只作开发/维护命令。 */
            logbuf_append(KF_LV_I, KF_EVT_CMD_BOOTLOADER, KF_LINK_BLE, 0, 0, 0, 0, 0);
            rc = 0;
            kf_enter_bootloader();   /* 不返回 */
        }
        /* KF_CMD_OTA_DATA 走 OTA 特征裸字节流，不在 CMD 里重复实现 */
    }

    cJSON_Delete(root);
    if (rc == -1) {
        logbuf_append(KF_LV_W, KF_EVT_GENERIC_ERROR, KF_LINK_BLE,
                      0, 0, 0, KF_ERR_UNKNOWN, 0);
    }
    return rc;
}

/* ---------------- MACRO：op / id / title / text ---------------- */

static int handle_macro(const char *json, size_t n)
{
    cJSON *root = parse_json(json, n);
    if (!root) { return -1; }
    const cJSON *jop = cJSON_GetObjectItemCaseSensitive(root, KF_MACRO_KEY_OP);
    const cJSON *jid = cJSON_GetObjectItemCaseSensitive(root, KF_MACRO_KEY_ID);
    const cJSON *jtitle = cJSON_GetObjectItemCaseSensitive(root, KF_MACRO_KEY_TITLE);
    const cJSON *jtext = cJSON_GetObjectItemCaseSensitive(root, KF_MACRO_KEY_TEXT);
    const char *op = cJSON_GetStringValue(jop);
    int rc = -1;
    uint32_t id = 0;
    value_to_u32(jid, &id);

    if (op && strcmp(op, KF_MACRO_OP_PUT) == 0) {
        const char *text = cJSON_GetStringValue(jtext);
        const char *title = cJSON_GetStringValue(jtitle);
        if (text && id < KF_MACRO_MAX_COUNT) {
            rc = macro_put((uint8_t)id, title,
                           (const uint8_t *)text, strlen(text));
        }
    } else if (op && strcmp(op, KF_MACRO_OP_DEL) == 0) {
        rc = macro_del((uint8_t)id);
        logbuf_append(KF_LV_I, KF_EVT_MACRO_SYNC, KF_LINK_BLE,
                      id, 0, 0, rc, 0);
    } else if (op && strcmp(op, KF_MACRO_OP_CLEAR) == 0) {
        rc = macro_clear();
        logbuf_append(KF_LV_I, KF_EVT_MACRO_SYNC, KF_LINK_BLE,
                      0, 0, 0, rc, 0);
    }
    /* macro_put 内部已按白名单记 KF_EVT_MACRO_SYNC（只记 id 与长度） */
    cJSON_Delete(root);
    return rc;
}

/* token 格式校验：只接受 16..64 个 ASCII 十六进制字符。
 *
 * 🔴 为什么校验而不是直接存：token 会拼进 HTTP Authorization 头，
 *    含空格/换行/引号会在头里注入额外内容（header injection）。
 *    限定为 hex 是最省心的白名单 —— App 侧本来就生成随机 hex。
 *
 * 返回 true 表示格式合法。空串、超长、含非 hex 字符一律拒绝。 */
static bool kf_token_format_ok(const char *t)
{
    if (!t) { return false; }
    size_t n = strlen(t);
    if (n < 16 || n > 64) { return false; }
    for (size_t i = 0; i < n; ++i) {
        const char c = t[i];
        const bool hex = (c >= '0' && c <= '9') ||
                         (c >= 'a' && c <= 'f') ||
                         (c >= 'A' && c <= 'F');
        if (!hex) { return false; }
    }
    return true;
}

/* ---------------- WIFI：ssid / pass [/ token] → wifi_sta_provision ----------------
 *
 * 🔴 不打印密码、不回读、不写日志正文；wifi_sta_provision 只记事件码。
 *
 * 🔴 2026-12-10 新增可选字段 "token"：
 *
 * 背景：热点链路原来必然 401。原因是 token 由**设备**在配网时随机生成
 * 并写进 NVS，且契约规定「token 绝不回读」—— 于是 App 手里永远是空串，
 * 所有 HTTP 请求都被固件判 401。整条热点链路是死的。
 *
 * 解法：**反过来让 App 生成 token 并下发**。
 *   1. App 生成 32 字符随机 hex，同时存本机（AppContainer.sessionToken）
 *   2. 配网时把 token 一起经 BLE 发过来
 *   3. 设备直接存这个 token，不再自己 gen_token()
 *
 * 这样既满足了「设备不回读 token」（App 自己本来就知道），
 * 又让 App 能带正确的 Bearer 头。安全性不降级：
 *   - 通道是 BLE（配对/连接后才有），与原来下发密码同级
 *   - token 只存 NVS，日志只记「已设置」不记值
 *   - HTTP 侧仍然拒绝写 token（apply_cfg_item 里那道判断保留）
 *
 * 兼容性：不带 "token" 字段时行为与原来完全一致（设备自己生成）。
 * 这样旧版 App 仍能配网，只是热点链路仍不可用（它本来也不可用）。
 */
static int handle_wifi(const char *json, size_t n)
{
    cJSON *root = parse_json(json, n);
    if (!root) { return -1; }
    const cJSON *ss = cJSON_GetObjectItemCaseSensitive(root, "ssid");
    if (!ss) { ss = cJSON_GetObjectItemCaseSensitive(root, KF_CFG_WIFI_SSID); }
    const cJSON *pw = cJSON_GetObjectItemCaseSensitive(root, "pass");
    if (!pw) { pw = cJSON_GetObjectItemCaseSensitive(root, KF_CFG_WIFI_PASS); }

    const char *ssid = cJSON_GetStringValue(ss);
    const char *pass = cJSON_GetStringValue(pw);
    int rc = -1;
    if (ssid && pass && ssid[0] != '\0') {
        rc = wifi_sta_provision(ssid, pass);

        /* 可选：App 下发的 token。只在配网成功且格式合法时采用。 */
        if (rc == 0) {
            const cJSON *tk = cJSON_GetObjectItemCaseSensitive(root, "token");
            const char *token = cJSON_GetStringValue(tk);
            if (token && kf_token_format_ok(token)) {
                (void)cfg_set_str(KF_CFG_TOKEN, token);
                /* 🔴 只记「已采用 App token」这个事实，绝不记值本身 */
                logbuf_append(KF_LV_I, KF_EVT_CFG_CHANGED, KF_LINK_BLE,
                              0, (uint32_t)strlen(token), 0, 0, 1);
            }
        }
    }
    cJSON_Delete(root);
    return rc;
}

/* ---------------- CFG 特征：扁平 {"key":"value"} ---------------- */

static int handle_cfg_flat(const char *json, size_t n)
{
    cJSON *root = parse_json(json, n);
    if (!root || !cJSON_IsObject(root)) {
        if (root) { cJSON_Delete(root); }
        return -1;
    }
    int rc = 0;
    for (cJSON *it = root->child; it; it = it->next) {
        if (cfg_apply(it->string, it) != 0) { rc = -1; }
    }
    cJSON_Delete(root);
    logbuf_append(KF_LV_I, KF_EVT_CFG_CHANGED, KF_LINK_BLE,
                  0, 0, 0, rc, 0);
    return rc;
}

/* ---------------- 统一写入口（供 GATT access_cb 调用） ---------------- */

int kf_ble_on_write(uint8_t chr, const uint8_t *data, size_t n)
{
    if (!data || n == 0 || n >= KF_WR_BUF_CAP) { return -1; }
    /* 本地拷贝并补 NUL，便于 cJSON 解析；绝不把这段缓冲交给日志 */
    memcpy(s_wr_buf, data, n);
    s_wr_buf[n] = '\0';
    const char *json = (const char *)s_wr_buf;

    /* 🔴 访问密钥：设了 ctrl_key 后，非 CMD 特征（TEXT/MACRO/WIFI/CFG/OTA）未认证一律拒绝。
     * CMD 特征由 handle_cmd 内部按命令区分（auth/setkey/delkey 放行）。 */
    if (chr != KF_CHR_CMD) {
        char kb[KF_KEY_MAX]; cfg_get_str(KF_CFG_CTRL_KEY, kb, sizeof kb, "");
        if (kb[0] != '\0' && !s_authed) { return -1; }
    }

    switch (chr) {
        case KF_CHR_TEXT:  return text_input(data, n, KF_LINK_BLE);
        case KF_CHR_CMD:   return handle_cmd(json, n);
        case KF_CHR_MACRO: return handle_macro(json, n);
        case KF_CHR_WIFI:  return handle_wifi(json, n);
        case KF_CHR_CFG:   return handle_cfg_flat(json, n);
        case KF_CHR_OTA:   return ota_write(data, n);
        default:           return -1;
    }
}

/* ---------------- GATT access 回调 ---------------- */

static int gatt_access_cb(uint16_t conn_handle, uint16_t attr_handle,
                          struct ble_gatt_access_ctxt *ctxt, void *arg)
{
    (void)conn_handle; (void)attr_handle;
    uint8_t chr = (uint8_t)(uintptr_t)arg;

    if (ctxt->op == BLE_GATT_ACCESS_OP_WRITE_CHR) {
        /* 🔴 先判空再解引用（原来 OS_MBUF_PKTLEN(ctxt->om) 写在判空之前）。
         * NimBLE 写路径保证 om 非空，但静态分析会报，且顺序反了零成本。 */
        if (!ctxt->om) { return BLE_ATT_ERR_INVALID_ATTR_VALUE_LEN; }
        uint16_t len = OS_MBUF_PKTLEN(ctxt->om);
        if (len == 0 || len >= KF_WR_BUF_CAP) {
            return BLE_ATT_ERR_INVALID_ATTR_VALUE_LEN;
        }
        uint16_t copied = 0;
        if (ble_hs_mbuf_to_flat(ctxt->om, s_wr_buf,
                                (uint16_t)(KF_WR_BUF_CAP - 1), &copied) != 0) {
            return BLE_ATT_ERR_UNLIKELY;
        }
        /* 诊断：记录实际收到的字节数与特征号（2026-12-10 加）。
         * 🔴 用独立事件码 3013：原来复用 3000（收帧）会和 transport 内部
         *    那条 3000 混淆，排查「发了新帧但 U 盘没变」时误导过。
         * seq=copied（实际拷贝字节数）, len=len（mbuf 总长）, a1=特征号。 */
        logbuf_append(KF_LV_I, KF_EVT_BLE_WRITE_IN, KF_LINK_BLE,
                      (uint32_t)copied, (uint32_t)len, 0, (int32_t)chr, 0);
        return kf_ble_on_write(chr, s_wr_buf, copied) == 0
               ? 0 : BLE_ATT_ERR_UNLIKELY;
    }

    if (ctxt->op == BLE_GATT_ACCESS_OP_READ_CHR) {
        if (chr == KF_CHR_STATUS) {
            char json[256];
            size_t n = build_status(json, sizeof(json));
            /* 🔴 snprintf 返回的是「本该写入的长度」，超过缓冲说明被截断。
             * 原实现只判 n==0，n 超过 256 时 os_mbuf_append 会从栈数组里
             * 读出界外数据（栈内容经 BLE 外泄 + 可能崩）。
             * NOTIFY 路径有判 n >= sizeof(json)，READ 路径漏了 —— 两处必须一致。
             * 目前字段上限约 160 字节打不爆，但给 STATUS 加字段就会踩到。 */
            if (n == 0 || n >= sizeof(json)) { return BLE_ATT_ERR_UNLIKELY; }
            return os_mbuf_append(ctxt->om, json, (uint16_t)n) == 0
                   ? 0 : BLE_ATT_ERR_INSUFFICIENT_RES;
        }
        if (chr == KF_CHR_LOG) {
            size_t n = logbuf_export_since(0, s_log_buf, sizeof(s_log_buf));
            if (n == 0) { return 0; }
            return os_mbuf_append(ctxt->om, s_log_buf, (uint16_t)n) == 0
                   ? 0 : BLE_ATT_ERR_INSUFFICIENT_RES;
        }
        if (chr == KF_CHR_CFG) {
            /* 只读回非敏感设置的当前值；wifi_pass / token 绝不回读（契约 §9 红线）。
             * 🔴 keyseq_tpl 也要回读：App 靠它确认「直接输入 / 摆渡」模板是否
             *    真的设进去了。不回读的话写失败也看不出来（真机踩过）。 */
            char mode[8] = KF_DEFAULT_MODE, profile[8] = KF_DEFAULT_PROFILE;
            cfg_get_str(KF_CFG_MODE, mode, sizeof(mode), KF_DEFAULT_MODE);
            cfg_get_str(KF_CFG_PROFILE, profile, sizeof(profile), KF_DEFAULT_PROFILE);
            char tpl[192];
            cfg_get_str(KF_CFG_KEYSEQ_TPL, tpl, sizeof(tpl), KF_KEYSEQ_TPL_DEFAULT);
            /* 🔴 key_delay 也必须回读（2026-12-11）：
             * 之前漏了，App 读不到就显示默认值，用户以为设置没生效。
             * 和 profile_drive 是同一类问题。 */
            uint32_t kdelay = cfg_get_u32(KF_CFG_KEY_DELAY,
                                          KF_DEFAULT_KEY_DELAY_MS);
            char json[448];
            int n = snprintf(json, sizeof(json),
                             "{\"%s\":\"%s\",\"%s\":\"%s\",\"%s\":\"%s\","
                             "\"%s\":%u}",
                             KF_CFG_MODE, mode, KF_CFG_PROFILE, profile,
                             KF_CFG_KEYSEQ_TPL, tpl,
                             KF_CFG_KEY_DELAY, (unsigned)kdelay);
            if (n <= 0) { return BLE_ATT_ERR_UNLIKELY; }
            return os_mbuf_append(ctxt->om, json, (uint16_t)n) == 0
                   ? 0 : BLE_ATT_ERR_INSUFFICIENT_RES;
        }
        /* WIFI 特征只写不回读；其余特征不提供读 */
        return BLE_ATT_ERR_READ_NOT_PERMITTED;
    }
    return BLE_ATT_ERR_UNLIKELY;
}

/* ---------------- GATT 表：8 个特征，UUID 全用 KF_UUID128_LE(mid) ---------------- */

#define KF_CHR_FLAGS_W  (BLE_GATT_CHR_F_WRITE | BLE_GATT_CHR_F_WRITE_NO_RSP)
#define KF_CHR_FLAGS_N  (BLE_GATT_CHR_F_READ | BLE_GATT_CHR_F_NOTIFY)

static const struct ble_gatt_chr_def s_chrs[] = {
    { .uuid = (const ble_uuid_t *)&s_uuid_text,   .access_cb = gatt_access_cb,
      .arg = (void *)(uintptr_t)KF_CHR_TEXT,  .flags = KF_CHR_FLAGS_W,
      .val_handle = &s_val[KF_CHR_TEXT] },
    { .uuid = (const ble_uuid_t *)&s_uuid_macro,  .access_cb = gatt_access_cb,
      .arg = (void *)(uintptr_t)KF_CHR_MACRO, .flags = KF_CHR_FLAGS_W,
      .val_handle = &s_val[KF_CHR_MACRO] },
    { .uuid = (const ble_uuid_t *)&s_uuid_cmd,    .access_cb = gatt_access_cb,
      .arg = (void *)(uintptr_t)KF_CHR_CMD,   .flags = KF_CHR_FLAGS_W,
      .val_handle = &s_val[KF_CHR_CMD] },
    { .uuid = (const ble_uuid_t *)&s_uuid_status, .access_cb = gatt_access_cb,
      .arg = (void *)(uintptr_t)KF_CHR_STATUS,.flags = KF_CHR_FLAGS_N,
      .val_handle = &s_val[KF_CHR_STATUS] },
    { .uuid = (const ble_uuid_t *)&s_uuid_cfg,    .access_cb = gatt_access_cb,
      .arg = (void *)(uintptr_t)KF_CHR_CFG,   .flags = KF_CHR_FLAGS_W | BLE_GATT_CHR_F_READ,
      .val_handle = &s_val[KF_CHR_CFG] },
    { .uuid = (const ble_uuid_t *)&s_uuid_wifi,   .access_cb = gatt_access_cb,
      .arg = (void *)(uintptr_t)KF_CHR_WIFI,  .flags = KF_CHR_FLAGS_W,
      .val_handle = &s_val[KF_CHR_WIFI] },
    { .uuid = (const ble_uuid_t *)&s_uuid_log,    .access_cb = gatt_access_cb,
      .arg = (void *)(uintptr_t)KF_CHR_LOG,   .flags = KF_CHR_FLAGS_N,
      .val_handle = &s_val[KF_CHR_LOG] },
    { .uuid = (const ble_uuid_t *)&s_uuid_ota,    .access_cb = gatt_access_cb,
      .arg = (void *)(uintptr_t)KF_CHR_OTA,   .flags = KF_CHR_FLAGS_W,
      .val_handle = &s_val[KF_CHR_OTA] },
    { 0 },
};

static const struct ble_gatt_svc_def s_gatt_svcs[] = {
    { .type = BLE_GATT_SVC_TYPE_PRIMARY,
      .uuid = (const ble_uuid_t *)&s_uuid_service,
      .characteristics = s_chrs },
    { 0 },
};

/* ---------------- GAP：广播 / 连接事件 / 2M PHY / DLE / 退避重连 ---------------- */

static void start_advertising(void)
{
    if (!s_started) { return; }

    struct ble_hs_adv_fields fields;
    memset(&fields, 0, sizeof(fields));
    fields.flags = BLE_HS_ADV_F_DISC_GEN | BLE_HS_ADV_F_BREDR_UNSUP;
    const char *name = ble_svc_gap_device_name();
    if (!name) { name = "KeyFerry"; }
    fields.name = (const uint8_t *)name;
    fields.name_len = (uint8_t)strlen(name);
    fields.name_is_complete = 1;
    /* 广播 128-bit 服务 UUID，App 按 UUID 扫描即可定位设备 */
    fields.uuids128 = &s_uuid_service;
    fields.num_uuids128 = 1;
    fields.uuids128_is_complete = 1;

    int rc = ble_gap_adv_set_fields(&fields);
    if (rc != 0) {
        logbuf_append(KF_LV_W, KF_EVT_LINK_FAILED, KF_LINK_BLE, 0, 0, 0, rc, 0);
        return;
    }

    struct ble_gap_adv_params params;
    memset(&params, 0, sizeof(params));
    params.conn_mode = BLE_GAP_CONN_MODE_UND;
    params.disc_mode = BLE_GAP_DISC_MODE_GEN;
    params.itvl_min = BLE_GAP_ADV_ITVL_MS(100);
    params.itvl_max = BLE_GAP_ADV_ITVL_MS(150);

    /* 🔴 启动前先问协议栈「现在在广播吗」（2026-12-10 改进）。
     *
     * 原来直接 ble_gap_adv_start()，撞到 BLE_HS_EALREADY 就静默返回，
     * 靠 2 秒轮询的 adv_watchdog_task 兜底恢复 —— 属于绕路方案。
     * ble_gap_adv_active() 是 NimBLE 公开 API（ble_gap.h:2271），
     * 先查再启就能避免绝大多数 EALREADY。
     *
     * 保留看门狗作双保险：真机上确实出现过「一次 start 被吞就再也不广播」
     * （事件 2008 ADV_RECOVER），说明还有其它路径会让广播悄悄停掉。
     * 用一行预检 + 原有兜底，比只信一边稳妥。 */
    if (!ble_gap_adv_active()) {
        rc = ble_gap_adv_start(s_own_addr_type, NULL, BLE_HS_FOREVER,
                               &params, gap_event_cb, NULL);
        if (rc == BLE_HS_EALREADY) {
            /* 竞态窗口：预检通过但期间被别人启动了。不 stop，交给看门狗。 */
            return;
        }
        if (rc != 0) {
            logbuf_append(KF_LV_W, KF_EVT_LINK_FAILED, KF_LINK_BLE, 0, 0, 0, rc, 0);
        }
    }
}

/* 广播看门狗：每 2 秒检查一次「应该广播却没广播」并纠正。
 *
 * 🔴 为什么需要它：原来的实现只在 DISCONNECT 事件里通知一次重播任务，
 * 若那一次 start_advertising 因 BLE_HS_EALREADY 被静默跳过，设备就永远
 * 不再广播 —— 表现为「USB 侧一切正常，但手机搜不到 KeyFerry，只能拔插」。
 * 轮询比事件更可靠，代价只是每 2 秒一次状态比较。
 *
 * 🔴 必须避开连接建立/断开的瞬间：那时 s_connected 可能还没更新，
 * 误判成「没广播」去调 ble_gap_adv_stop() 会打断正在进行的 GATT 操作，
 * 表现为「连上了但服务发现永远不回调」。所以用时间戳做 3 秒冷却。 */
static void adv_watchdog_task(void *arg)
{
    (void)arg;
    while (1) {
        vTaskDelay(pdMS_TO_TICKS(2000));
        if (!s_started || s_connected || !ble_hs_synced()) { continue; }
        if (ble_gap_adv_active()) { continue; }
        /* 距离上次连接状态变化不足 3 秒就跳过，避免打断握手 */
        if ((xTaskGetTickCount() - s_last_conn_change_tick) < pdMS_TO_TICKS(3000)) {
            continue;
        }
        logbuf_append(KF_LV_W, KF_EVT_BLE_ADV_RECOVER, KF_LINK_BLE,
                      0, 0, 0, 0, 0);
        start_advertising();
    }
}


/* 断连指数退避后重广播。任务等待通知，避免在 host 回调里阻塞。 */
static void adv_retry_task(void *arg)
{
    (void)arg;
    while (1) {
        ulTaskNotifyTake(pdTRUE, portMAX_DELAY);
        vTaskDelay(pdMS_TO_TICKS(s_backoff_ms));
        if (s_started && !s_connected && ble_hs_synced()) {
            start_advertising();
        }
    }
}

static void schedule_reconnect(void)
{
    s_backoff_ms = (s_backoff_ms < KF_BACKOFF_MAX_MS)
                   ? s_backoff_ms * 2u : KF_BACKOFF_MAX_MS;
    if (s_backoff_ms > KF_BACKOFF_MAX_MS) { s_backoff_ms = KF_BACKOFF_MAX_MS; }
    if (s_adv_task) { xTaskNotifyGive(s_adv_task); }
    else if (s_started) { start_advertising(); }  /* 无任务时退化为立即重播 */
}

static int gap_event_cb(struct ble_gap_event *ev, void *arg)
{
    (void)arg;
    if (!ev) { return 0; }
    switch (ev->type) {
        case BLE_GAP_EVENT_CONNECT:
            s_last_conn_change_tick = xTaskGetTickCount();
            if (ev->connect.status == 0) {
                s_connected = true;
                s_conn_handle = ev->connect.conn_handle;
                { char kb[KF_KEY_MAX]; cfg_get_str(KF_CFG_CTRL_KEY, kb, sizeof kb, ""); s_authed = (kb[0] == '\0'); }
                s_backoff_ms = KF_BACKOFF_MIN_MS;   /* 连接成功，退避复位 */
                logbuf_append(KF_LV_I, KF_EVT_BLE_CONNECTED, KF_LINK_BLE,
                              0, 0, 0, 0, 0);
                /* 2M PHY 优先，保留 1M 掩码供对端不支持时回落 */
                ble_gap_set_prefered_le_phy(s_conn_handle,
                    BLE_GAP_LE_PHY_2M_MASK | BLE_GAP_LE_PHY_1M_MASK,
                    BLE_GAP_LE_PHY_2M_MASK | BLE_GAP_LE_PHY_1M_MASK, 0);
                /* DLE 251，2120us 为 251 字节的保守发送时长 */
                ble_gap_set_data_len(s_conn_handle, KF_BLE_DLE_SIZE, 0x0848);
                /* 🔴 绝不主动 ble_gap_security_initiate()。真机 2026-12-08 实测：
                 *
                 * 1) 连接后立刻发 Security Request 会打断主机的服务发现 ——
                 *    「连上了 status=0、MTU 也协商到 517，但 onServicesDiscovered
                 *    永不回调」，App 判定失败并反复重连，一次数据都发不出去。
                  * 2) 延迟 1.5 秒发也不行：部分 Android 13 设备回
                 *    auth_req=0x2d（SC + **MITM** + Bonding + CT2），而设备是
                 *    io_cap=4（NoInputNoOutput）。MITM 配 NoInputNoOutput 协商不出
                 *    配对方式 → 等 30 秒超时 → "Pairing failed - prepare to
                 *    remove ACL" → 连接被拆掉。
                 *
                 * 结论：不主动请求加密。用户在系统蓝牙设置里点配对时，
                 * Android 会自己发起 SMP，我们的 sm_* 配置会正常响应；
                 * 不配对的主机（Windows / 脚本）也能正常读写 GATT。 */
                ble_svc_notify_status();
            } else {
                s_connected = false;
                s_conn_handle = KF_CONN_NONE;
                s_authed = false;
                logbuf_append(KF_LV_W, KF_EVT_LINK_FAILED, KF_LINK_BLE,
                              0, 0, 0, ev->connect.status, 0);
                schedule_reconnect();
            }
            break;

        case BLE_GAP_EVENT_DISCONNECT:
            s_last_conn_change_tick = xTaskGetTickCount();
            s_connected = false;
            s_conn_handle = KF_CONN_NONE;
            s_authed = false;
            logbuf_append(KF_LV_I, KF_EVT_BLE_DISCONNECTED, KF_LINK_BLE,
                          0, 0, 0, ev->disconnect.reason, 0);
            schedule_reconnect();
            break;

        case BLE_GAP_EVENT_ADV_COMPLETE:
            if (s_started && !s_connected) { start_advertising(); }
            break;

        case BLE_GAP_EVENT_SUBSCRIBE:
            /* App 订阅 STATUS/LOG 的 CCCD 后立刻推一次当前状态 */
            if (s_connected) { ble_svc_notify_status(); }
            break;

        /* ---- 配对 / 加密事件：不记正文，只记事件码 ---- */
        case BLE_GAP_EVENT_ENC_CHANGE:
            if (ev->enc_change.status == 0) {
                logbuf_append(KF_LV_I, KF_EVT_BLE_ENCRYPTED, KF_LINK_BLE,
                              0, 0, 0, 0, 0);
            } else {
                /* 加密失败通常是「用户取消配对」或「对端密钥丢失」。
                 * 不断开连接：非加密读写在本固件里仍被允许（见 gatt_access_cb），
                 * 这样即使配对失败，App 也还能用，只是系统层看不到「已连接」。 */
                logbuf_append(KF_LV_W, KF_EVT_BLE_ENC_FAIL, KF_LINK_BLE,
                              0, 0, 0, ev->enc_change.status, 0);
            }
            break;

        case BLE_GAP_EVENT_PASSKEY_ACTION: {
            /* 🔴 Just Works 下正常情况下不会走到这里（无 MITM、无配对码）。
             *
             * 保留这个分支只为兜底：万一某台主机强制要求配对码，
             * 至少把 action 记进日志便于排查，并尽量让它走通。
             *
             * 历史（2026-12-09）：曾用 DISPLAY_ONLY + 静态码 123456，
             * 小米平板 5 能弹框输入并配对成功，但红米 K90 作为发起方
             * 强制走 SC 的 NUMCMP（数字比对），该数字由 DHKey 派生、
             * 固件无法指定 → 1~2 秒后必然失败。故整体改为 Just Works。 */
            uint8_t act = ev->passkey.params.action;
            logbuf_append(KF_LV_W, KF_EVT_BLE_PAIR_DISP, KF_LINK_BLE,
                          0, 0, 0, (int32_t)act, 0);
            struct ble_sm_io io;
            memset(&io, 0, sizeof(io));
            io.action = act;
            if (act == BLE_SM_IOACT_NUMCMP) {
                io.numcmp_accept = 1;    /* 接受数字比对，尽量不让配对中断 */
            } else if (act == BLE_SM_IOACT_DISP ||
                       act == BLE_SM_IOACT_INPUT ||
                       act == BLE_SM_IOACT_STATIC) {
                io.passkey = KF_BLE_PASSKEY;
            } else {
                break;                   /* NONE / OOB 无需注入 */
            }
            {
                int rc = ble_sm_inject_io(ev->passkey.conn_handle, &io);
                if (rc != 0) {
                    logbuf_append(KF_LV_E, KF_EVT_BLE_ENC_FAIL, KF_LINK_BLE,
                                  0, 0, 0, rc, 0);
                }
            }
            break;
        }

        case BLE_GAP_EVENT_REPEAT_PAIRING: {
            /* 主机用旧密钥来配对（常见于手机删了配对记录、设备还留着 bond）。
             * 删掉旧 bond 再让主机重新配对，否则会一直失败。 */
            struct ble_gap_conn_desc desc;
            if (ble_gap_conn_find(ev->repeat_pairing.conn_handle, &desc) == 0) {
                ble_store_util_delete_peer(&desc.peer_id_addr);
            }
            return BLE_GAP_REPEAT_PAIRING_RETRY;
        }

        case BLE_GAP_EVENT_MTU:
        case BLE_GAP_EVENT_PHY_UPDATE_COMPLETE:
        case BLE_GAP_EVENT_DATA_LEN_CHG:
        case BLE_GAP_EVENT_CONN_UPDATE:
        case BLE_GAP_EVENT_NOTIFY_TX:
            /* 协商结果只影响链路速率，不记正文、不改业务状态 */
            break;

        default:
            break;
    }
    return 0;
}

/* ---------------- NimBLE host 回调与启动编排 ---------------- */

static void on_stack_reset(int reason)
{
    s_connected = false;
    s_conn_handle = KF_CONN_NONE;
    logbuf_append(KF_LV_W, KF_EVT_LINK_FAILED, KF_LINK_BLE,
                  0, 0, 0, reason, 0);
}

static void on_stack_sync(void)
{
    int rc = ble_hs_util_ensure_addr(0);
    if (rc != 0) {
        logbuf_append(KF_LV_E, KF_EVT_LINK_FAILED, KF_LINK_BLE, 0, 0, 0, rc, 0);
        return;
    }
    rc = ble_hs_id_infer_auto(0, &s_own_addr_type);
    if (rc != 0) {
        logbuf_append(KF_LV_E, KF_EVT_LINK_FAILED, KF_LINK_BLE, 0, 0, 0, rc, 0);
        return;
    }
    if (s_started) { start_advertising(); }
}

static void on_gatt_register(struct ble_gatt_register_ctxt *ctxt, void *arg)
{
    /* 句柄由 s_chrs[].val_handle 指针在注册时自动回填，此处只保留注册钩子 */
    (void)ctxt; (void)arg;
}

static void kf_host_task(void *param)
{
    (void)param;
    ESP_LOGI(TAG, "NimBLE host task 启动");
    nimble_port_run();                 /* 阻塞直到 nimble_port_stop() */
    nimble_port_freertos_deinit();
}

void ble_svc_init(void)
{
    memset(s_val, 0, sizeof(s_val));
    s_started = false;
    s_host_started = false;
    s_connected = false;
    s_conn_handle = KF_CONN_NONE;
    s_backoff_ms = KF_BACKOFF_MIN_MS;
    s_adv_task = NULL;
}

void ble_svc_start(void)
{
    if (s_started) { return; }
    s_started = true;

    if (!s_host_started) {
        esp_err_t err = nimble_port_init();
        if (err != ESP_OK) {
            s_started = false;
            logbuf_append(KF_LV_E, KF_EVT_LINK_FAILED, KF_LINK_BLE,
                          0, 0, 0, (int32_t)err, 0);
            return;
        }
        ble_hs_cfg.reset_cb = on_stack_reset;
        ble_hs_cfg.sync_cb = on_stack_sync;
        ble_hs_cfg.gatts_register_cb = on_gatt_register;
        ble_hs_cfg.store_status_cb = ble_store_util_status_rr;

        /* ---- BLE 配对 / 绑定（SMP） ----
         * 🔴 原实现完全没配这几项，等于「不支持配对」：
         *    Android 从系统设置点配对时设备不应答 → 配对失败；
         *    不产生 bond → 安卓蓝牙列表里永远看不到「已连接」。
         *
         * 🔴 为什么从 NoInputNoOutput 改成 KeyboardOnly（2026-12-08 真机实测）：
         *
         * Android 8.0 起对 **HID 类** BLE 设备强制要求加密绑定；9.0~11 强制 HID
         * 必须绑定；**12+ 还会严格校验 IO Capability**。
         *
         * 之前的 NoInputNoOutput 走 Just Works，在 Android 13 上的实际表现是：
         *   Android 回 auth_req=0x2d（带 MITM 位）→ 设备无输入能力、协商不出
         *   配对方式 → 等 30 秒超时 → "Pairing failed - prepare to remove ACL"
         *   → 连接被拆掉，同时把主机的服务发现一起打断。
         * 症状就是「连上了 status=0、MTU 517，但 onServicesDiscovered 永不回调」。
         *
         * 改为 DISPLAY_ONLY + 固定 6 位 Passkey：
         *   Android 会弹「输入 KeyFerry 的配对码」，用户输入 123456 → 绑定成功。
         *   这条路在 Android 9~15 全版本可用，且比 Just Works 更安全。
         *
         * 🔴 为什么是 DISPLAY_ONLY 而不是 KEYBOARD_ONLY（2026-12-08 实测踩坑）：
         *   Android 自己的 io_cap = 4 = KeyboardDisplay（既能显示也能输入）。
         *   如果设备也用 KEYBOARD_ONLY（纯输入方），双方都是"输入方"、
         *   没有一方"显示"，SMP 协商不出配对方式，最终
         *   enc_change.status = 0x404 = BLE_HS_SM_US_ERR(4) = SMP_CONFIRM_VALUE_ERR
         *   （配对码确认值校验失败），而且全程不会弹配对框。
         *   设备必须扮演 DISPLAY_ONLY（显示方），由 Android 负责输入。
         *   本设备没有屏幕，但静态配对码由固件直接提供给协议栈，
         *   相当于"固件代替屏幕把码告诉了协议栈"，用户仍是在手机上输入。
         *
         * 其他项：
         *   - sm_sc=1：LE Secure Connections（S3 支持；SC 下的 Passkey 更安全）
         *   - sm_bonding=1：密钥存 NVS（CONFIG_BT_NIMBLE_MAX_BONDS=3），重连不再配对
         *   - sm_mitm=1：Passkey 本身就是 MITM 保护，必须开
         */
        ble_hs_cfg.sm_io_cap      = BLE_HS_IO_NO_INPUT_OUTPUT;
        ble_hs_cfg.sm_mitm        = 0;   /* Just Works：不要 MITM */
        /* 🔴 最终方案：Just Works（无配对码），2026-12-09 定论。
         *
         * ---- 为什么放弃 Passkey ----
         * 同一台设备、同一个固件，两台手机的配对变体不同：
         *   - 小米平板 5 ：弹「输入配对码」，输 123456 → 成功 ✅
         *   - 红米 K90    ：只显示一串数字 + 取消按钮，1~2 秒后配对失败 ❌
         *
         * 查协议栈确认（日志实测 a2=13，即 sm_static_passkey=1 / sm_sc=0）：
         *   K90 作为发起方**强制走 SC**，即使我们 authreq 不带 SC 位。
         *   SC 下的 NUMCMP（数字比对）其数字由双方 DHKey 派生，是规范行为，
         *   固件无法指定、也拒绝不了 —— Passkey 在 K90 上无解。
         *
         * ---- 为什么 Just Works 可行 ----
         * 2026-12-12：放弃「BLE 链路加密」（Just Works 谁都能配，且会破坏发送）。
         * 改用 **App 级访问密钥**：NVS 存 ctrl_key，见 handle_cmd 的 auth/setkey/delkey。
         * 未设密钥时完全开放；设了密钥后，连接须先 auth 才受理文本/命令/OTA。
         *
         * 🔴 必须同时关掉 static_passkey：它会把 sm_mitm 强置 1
         *    （见 ble_sm.c 的 ble_sm_configure_static_passkey），
         *    而 MITM=1 又要求配对码，会重新引入弹框。 */
        ble_hs_cfg.sm_sc          = 0;   /* 关 SC，避免 NUMCMP */
        ble_hs_cfg.sm_bonding     = 0;   /* 不产生 bond（访问控制改用 App 级密钥）*/
        /* 🔴 bonding=0 时这两个分发配置是空转（不存 bond 就没有密钥可分发）。
         * 保留是为了将来若要开 bonding 时不必再查文档；
         * 官方 bleprph 里这两行是与 sm_bonding=1 配套出现的。 */
        ble_hs_cfg.sm_our_key_dist   = BLE_SM_PAIR_KEY_DIST_ENC | BLE_SM_PAIR_KEY_DIST_ID;
        ble_hs_cfg.sm_their_key_dist = BLE_SM_PAIR_KEY_DIST_ENC | BLE_SM_PAIR_KEY_DIST_ID;

        ble_svc_gap_init();
        ble_svc_gatt_init();
        ble_svc_gap_device_name_set("KeyFerry");
        /* appearance：0x03C1 = HID Keyboard。让 Android 在系统蓝牙列表里
         * 按「输入设备」归类并显示连接状态；不设的话只当通用外设，列表里
         * 不显示已连接。注意这只是外观提示，不影响我们的自定义 GATT 服务。 */
        ble_svc_gap_device_appearance_set(0x03C1);

        int rc = ble_gatts_count_cfg(s_gatt_svcs);
        if (rc == 0) { rc = ble_gatts_add_svcs(s_gatt_svcs); }
        if (rc != 0) {
            s_started = false;
            logbuf_append(KF_LV_E, KF_EVT_GENERIC_ERROR, KF_LINK_BLE,
                          0, 0, 0, rc, 0);
            return;
        }
        ble_store_config_init();

        /* 🔴 不调用 ble_sm_configure_static_passkey()（2026-12-09 改 Just Works）。
         * 那个 API 内部会执行 `ble_hs_cfg.sm_mitm = 1`（见 ble_sm.c），
         * 而 MITM=1 必然要求配对码 → 手机重新弹框 → K90 又走 NUMCMP 死循环。
         * Just Works 的前提就是 mitm=0 + 无静态码。 */

        /* 诊断：把 SMP 最终配置打出来（保持这条，便于日后排查配对问题）。
         * seq = sm_static_passkey_val（Just Works 下应为 0）
         * a1  = 0（保留位）
         * a2  = sm_static_passkey(bit0) | sm_sc(bit1) | sm_mitm(bit2) | sm_bonding(bit3)
         * Just Works 期望 a2 = 0（四项全 0）。 */
        int32_t flags = (int32_t)((ble_hs_cfg.sm_static_passkey ? 1 : 0) |
                                  (ble_hs_cfg.sm_sc            ? 2 : 0) |
                                  (ble_hs_cfg.sm_mitm          ? 4 : 0) |
                                  (ble_hs_cfg.sm_bonding       ? 8 : 0));
        logbuf_append(KF_LV_I, KF_EVT_BLE_PAIR_DISP, KF_LINK_BLE,
                      ble_hs_cfg.sm_static_passkey_val,
                      0, 0, 0, flags);

        nimble_port_freertos_init(kf_host_task);   /* on_sync 里自动开广播 */
        s_host_started = true;
    } else {
        /* host 已在跑（链路从热点切回 BLE）：只重新开广播，不重复 init */
        if (ble_hs_synced()) { start_advertising(); }
    }

    if (!s_adv_task) {
        xTaskCreate(adv_retry_task, "kf_ble_adv", 3072, NULL, 5, &s_adv_task);
    }
    if (!s_wd_task) {
        xTaskCreate(adv_watchdog_task, "kf_ble_wd", 2560, NULL, 3, &s_wd_task);
    }
}

void ble_svc_stop(void)
{
    if (!s_started) { return; }
    s_started = false;
    s_connected = false;
    if (s_conn_handle != KF_CONN_NONE) {
        ble_gap_terminate(s_conn_handle, BLE_ERR_REM_USER_CONN_TERM);
    }
    s_conn_handle = KF_CONN_NONE;
    ble_gap_adv_stop();
    logbuf_append(KF_LV_I, KF_EVT_BLE_DISCONNECTED, KF_LINK_BLE,
                  0, 0, 0, 0, 0);
}

#else /* KEYFERRY_HOST_TEST：host 单测不链接 NimBLE，保留纯状态桩 */

static bool s_started;
static bool s_connected;

void ble_svc_init(void) { s_started = false; s_connected = false; }
void ble_svc_start(void) { s_started = true; }
void ble_svc_stop(void) { s_started = false; s_connected = false; }
void ble_svc_notify_status(void) { (void)s_started; (void)s_connected; }
int  ble_svc_notify_log_chunk(const char *data, size_t n)
{ (void)data; (void)n; return 0; }
bool ble_svc_is_connected(void) { return s_connected; }
int  kf_ble_on_write(uint8_t chr, const uint8_t *data, size_t n)
{ return text_input(data, n, KF_LINK_BLE); }

#endif /* KEYFERRY_HOST_TEST */
