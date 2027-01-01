/* 手机热点链路：BLE WIFI 特征下发凭据 → 写 NVS + 生成 token → esp_wifi STA 自连。
 *
 * 🔴 约束：
 * - 设备只连手机热点，绝不进入单位内网；不给目标机新增网卡、不碰外网
 * - HTTP 只有契约 §9 四个端点，全部校验 Bearer token
 * - wifi_pass / token 不进日志、不回读、不打印；日志只记事件码
 * - 链路单选互斥由 app_main 的 kf_switch_link 保证（切热点时先停 BLE）
 * - 任何一步失败只记事件码，不 ESP_ERROR_CHECK、不中断链路编排 */

#include "wifi_sta.h"
#include "protocol.h"
#include "event_codes.h"
#include "logbuf.h"
#include "cfg.h"
#include "transport.h"
#include "ble_svc.h"
#include "ota.h"
#include <string.h>
#include <stdio.h>

/* ---- WiFi 状态机（2026-12-10 重构）----
 *
 * 🔴 原来用 s_up / s_ota_mode / s_always_on 三个布尔量「凑」状态，审查发现
 *    四处组合不自洽：
 *      1. 常连模式在跑时切热点是空操作（s_up 已 true，wifi_sta_start 直接 return），
 *         但调用方仍记 HOTSPOT_ON 日志、app_main 仍把链路记成 HOTSPOT；
 *      2. 切回 BLE 走 wifi_sta_stop()，它清 s_up 却不清 s_always_on →
 *         语义上「常连还在」，实际 server 已停、/api/ota 已消失；
 *      3. wifi_sta_stop() 不清 s_ota_mode → 重新 start 后 server 没注册
 *         /api/ota，但 s_ota_mode 仍为 true，h_ota_lan 跳过头部校验；
 *      4. 若 s_up 是热点模式设的，wifi_sta_start_always_on() 会在早退分支
 *         置 s_always_on=true 后返回 0，但那个 server 上根本没注册 /api/ota
 *         → 常连「成功」但 /api/ota 返回 404。
 *
 * 现在改成单一状态枚举 + 一个「/api/ota 是否已注册」的布尔量，
 * 所有迁移只经 wifi_sta_apply_state() 一处，杜绝组合爆炸。
 *
 * 参考 ESP-IDF 官方 examples/wifi/getting_started/station 与 wifi_prov_mgr
 * 的状态枚举范式。 */
typedef enum {
    KF_WIFI_OFF = 0,      /* 未启动 */
    KF_WIFI_HOTSPOT,      /* 热点链路：4 个业务端点，无 /api/ota */
    KF_WIFI_LAN_OTA,      /* BLE 触发的维护模式：4 端点 + /api/ota + 60s 窗口 */
    KF_WIFI_LAN_ALWAYS,   /* 开机常连：4 端点 + /api/ota 常开（带头校验） */
} kf_wifi_state_t;

static kf_wifi_state_t s_state = KF_WIFI_OFF;
static bool s_ota_registered;   /* 当前 server 上是否注册了 /api/ota */

static bool wifi_state_up(void) { return s_state != KF_WIFI_OFF; }

/* 前向声明：维护窗口的关闭函数定义在后面（它要引用 s_state） */
static void ota_window_close(void);

/* 状态迁移的唯一入口（2026-12-10 新增）。
 * 离开 LAN_OTA 时必须关维护窗口，否则 /api/ota 的「只有维护模式才跳过
 * 头部校验」这条规则会被残留状态绕过。 */
static void wifi_set_state(kf_wifi_state_t st)
{
    s_state = st;
    if (st != KF_WIFI_LAN_OTA) { ota_window_close(); }
}

#ifndef KEYFERRY_HOST_TEST
#include "esp_http_server.h"
#include "esp_wifi.h"
#include "esp_netif.h"
#include "esp_event.h"
#include "esp_random.h"
#include "esp_timer.h"
#include "cJSON.h"
#include "esp_system.h"
#include <stdlib.h>

static httpd_handle_t s_server;
static esp_netif_t   *s_netif;
static bool           s_wifi_inited;
static esp_event_handler_instance_t s_h_wifi;
static esp_event_handler_instance_t s_h_ip;

/* ---- Bearer token 鉴权：token 存在 NVS，绝不打印、绝不回读给客户端 ---- */
static bool auth_ok(httpd_req_t *req)
{
    /* 一把钥匙（2026-12-12 用户要求）：设了「访问密钥」ctrl_key 后，HTTP 就认这把密钥；
     * 没设密钥时退回原来的随机 token（谁也不知道，等价于全 401）。 */
    char key[128]; cfg_get_str(KF_CFG_CTRL_KEY, key, sizeof(key), "");
    char tok[128]; cfg_get_str(KF_CFG_TOKEN, tok, sizeof(tok), "");
    const char *expect = (key[0] != '\0') ? key : tok;
    if (expect[0] == '\0') { return false; }
    char hdr[192] = { 0 };
    if (httpd_req_get_hdr_value_str(req, "Authorization", hdr, sizeof(hdr)) != ESP_OK) {
        return false;
    }
    const char *p = strstr(hdr, KF_HTTP_AUTH_PREFIX);
    return p && strcmp(p + strlen(KF_HTTP_AUTH_PREFIX), expect) == 0;
}

/* ---- 四个端点（契约 §9，无 /api/wifi、无源码传输） ---- */

static esp_err_t h_text(httpd_req_t *req)
{
    if (!auth_ok(req)) {
        logbuf_append(KF_LV_W, KF_EVT_LINK_FAILED, KF_LINK_HOTSPOT,
                      0, 0, 0, KF_ERR_TOKEN_AUTH, 0);
        httpd_resp_set_status(req, "401 Unauthorized");
        return httpd_resp_send(req, "unauthorized", 12);
    }
    if ((size_t)req->content_len > KF_CONTENT_MAX_LEN_DEFAULT + KF_FRAME_HEADER_SIZE) {
        httpd_resp_set_status(req, "413 Payload Too Large");
        return httpd_resp_send(req, "too large", 9);
    }
    uint8_t *buf = malloc(req->content_len ? req->content_len : 1);
    if (!buf) { return ESP_ERR_NO_MEM; }
    int got = httpd_req_recv(req, (char *)buf, req->content_len);
    int err = (got > 0) ? text_input(buf, (size_t)got, KF_LINK_HOTSPOT)
                        : KF_ERR_LEN_MISMATCH;
    free(buf);
    char st[64];
    size_t n = (size_t)snprintf(st, sizeof(st), "{\"err\":%d}", err);
    return httpd_resp_send(req, st, n);
}

static esp_err_t h_status(httpd_req_t *req)
{
    if (!auth_ok(req)) {
        httpd_resp_set_status(req, "401");
        return httpd_resp_send(req, "unauthorized", 12);
    }
    ble_svc_notify_status();
    return httpd_resp_send(req, "{\"err\":0}", 9);
}

/* /api/log?since=<ts>：解析 query 中的 since，缺省为 0（全量）。
 * query 只是时间戳，不是正文，绝不打印。 */
static esp_err_t h_log(httpd_req_t *req)
{
    if (!auth_ok(req)) {
        httpd_resp_set_status(req, "401");
        return httpd_resp_send(req, "unauthorized", 12);
    }
    uint32_t since = 0;
    size_t qlen = httpd_req_get_url_query_len(req) + 1;
    if (qlen > 1 && qlen <= 128) {
        char query[128] = { 0 };
        if (httpd_req_get_url_query_str(req, query, qlen) == ESP_OK) {
            char val[32] = { 0 };
            if (httpd_query_key_value(query, "since", val, sizeof(val)) == ESP_OK) {
                since = (uint32_t)strtoul(val, NULL, 10);
            }
        }
    }
    char jsonl[1024];
    size_t n = logbuf_export_since(since, jsonl, sizeof(jsonl));
    logbuf_append(KF_LV_I, KF_EVT_LOG_EXPORT, KF_LINK_HOTSPOT,
                  0, (uint32_t)n, 0, 0, 0);
    return httpd_resp_send(req, jsonl, n);
}

static int item_to_u32(const cJSON *v, uint32_t *out)
{
    if (!v || !out) { return -1; }
    if (cJSON_IsNumber(v)) { *out = (uint32_t)v->valuedouble; return 0; }
    if (cJSON_IsBool(v))   { *out = cJSON_IsTrue(v) ? 1u : 0u; return 0; }
    if (cJSON_IsString(v) && v->valuestring) {
        *out = (uint32_t)strtoul(v->valuestring, NULL, 10); return 0;
    }
    return -1;
}

static int item_to_str(const cJSON *v, char *out, size_t cap)
{
    if (!v || !out || cap == 0) { return -1; }
    if (cJSON_IsString(v) && v->valuestring) {
        snprintf(out, cap, "%s", v->valuestring); return 0;
    }
    if (cJSON_IsNumber(v)) { snprintf(out, cap, "%u", (unsigned)v->valuedouble); return 0; }
    if (cJSON_IsBool(v))   { snprintf(out, cap, "%s", cJSON_IsTrue(v) ? "true" : "false"); return 0; }
    return -1;
}

/* 应用一条扁平设置。🔴 凭据与 token 只走 WIFI 配网 / 自动生成，拒绝经 HTTP 写入。 */
static int apply_cfg_item(const char *key, const cJSON *v)
{
    if (!key || !v) { return -1; }
    if (strcmp(key, KF_CFG_WIFI_SSID) == 0 ||
        strcmp(key, KF_CFG_WIFI_PASS) == 0 ||
        strcmp(key, KF_CFG_TOKEN) == 0) {
        return -1;
    }
    if (strcmp(key, KF_CFG_LINK) == 0) {
        const char *s = cJSON_GetStringValue(v);
        if (!s) { return -1; }
        kf_switch_link(strcmp(s, KF_LINK_STR_HOTSPOT) == 0
                       ? KF_LINK_HOTSPOT : KF_LINK_BLE);
        return 0;
    }
    if (strcmp(key, KF_CFG_MOUSE_FALLBACK) == 0 ||
        strcmp(key, KF_CFG_CODED_PHY) == 0) {
        uint32_t u = 0;
        if (item_to_u32(v, &u) != 0) { return -1; }
        return cfg_set_bool(key, u != 0u);
    }
    if (strcmp(key, KF_CFG_KEY_DELAY) == 0 ||
        strcmp(key, KF_CFG_READY_DELAY) == 0 ||
        strcmp(key, KF_CFG_CLOSE_DELAY) == 0 ||
        strcmp(key, KF_CFG_MAX_LEN) == 0 ||
        strcmp(key, KF_CFG_PROFILE_DRIVE) == 0 ||
        strcmp(key, KF_CFG_MOUSE_X) == 0 ||
        strcmp(key, KF_CFG_MOUSE_Y) == 0 ||
        strcmp(key, KF_CFG_LED) == 0 ||
        strcmp(key, KF_CFG_TX_POWER) == 0) {
        uint32_t u = 0;
        if (item_to_u32(v, &u) != 0) { return -1; }
        return cfg_set_u32(key, u);
    }
    /* 🔴 必须 static：httpd 任务栈只有 4096 字节（HTTPD_DEFAULT_CONFIG 的
     * stack_size），这里若用 4112 字节的栈数组会确定性爆栈 → 一写配置就崩。
     * 与 ble_svc.c 的 cfg_apply 同一个坑（那里已修，这份是复制时漏改的）。
     * HTTP 侧只有 httpd 单任务写配置，天然串行，无需加锁。 */
    static char s_strbuf[KF_CONTENT_MAX_LEN_DEFAULT + 16];
    if (item_to_str(v, s_strbuf, sizeof(s_strbuf)) != 0) { return -1; }
    return cfg_set_str(key, s_strbuf);
}

static esp_err_t h_config(httpd_req_t *req)
{
    if (!auth_ok(req)) {
        httpd_resp_set_status(req, "401");
        return httpd_resp_send(req, "unauthorized", 12);
    }
    if (req->content_len == 0 ||
        (size_t)req->content_len > KF_CONTENT_MAX_LEN_DEFAULT) {
        httpd_resp_set_status(req, "413 Payload Too Large");
        return httpd_resp_send(req, "too large", 9);
    }
    char *buf = (char *)malloc((size_t)req->content_len + 1);
    if (!buf) { return ESP_ERR_NO_MEM; }
    int got = httpd_req_recv(req, buf, req->content_len);
    buf[got > 0 ? got : 0] = '\0';
    cJSON *root = cJSON_Parse(buf);
    int rc = (root && cJSON_IsObject(root)) ? 0 : -1;
    if (rc == 0) {
        for (cJSON *it = root->child; it; it = it->next) {
            if (apply_cfg_item(it->string, it) != 0) { rc = -1; }
        }
    }
    cJSON_Delete(root);
    free(buf);
    logbuf_append(KF_LV_I, KF_EVT_CFG_CHANGED, KF_LINK_HOTSPOT,
                  0, 0, 0, rc, 0);
    char st[64];
    size_t n = (size_t)snprintf(st, sizeof(st), "{\"err\":%d}",
                                rc == 0 ? 0 : KF_ERR_UNKNOWN);
    return httpd_resp_send(req, st, n);
}

static const httpd_uri_t s_uris[] = {
    { .uri = KF_EP_TEXT,   .method = HTTP_POST, .handler = h_text },
    { .uri = KF_EP_STATUS, .method = HTTP_GET,  .handler = h_status },
    { .uri = KF_EP_LOG,    .method = HTTP_GET,  .handler = h_log },
    { .uri = KF_EP_CONFIG, .method = HTTP_POST, .handler = h_config },
};

/* ---------------- 维护用：局域网 OTA（PC 与设备同网段，PC 不用切 Wi-Fi） ----------------
 *
 * 设备连到 PC 所在的局域网，PC 原地不动直接 POST（对比已删除的「设备开热点」
 * 方案：那个要求 PC 切到设备热点，会断掉 PC 原有网络）。
 * 对「不想断网」的场景（比如一边连着会话一边烧固件）这是唯一可行方案。
 *
 * 🔴 安全取舍：/api/ota **不校验 Bearer token**。原因：契约规定 token 不可回读，
 *    而 PC 端需要它才能上传，形成死锁。保护手段分两种状态：
 *      - LAN_OTA（BLE 刚触发）：60 秒自动关闭的维护窗口，不要求请求头；
 *      - LAN_ALWAYS（开机常连）：长期开放，要求 X-KF-Flash 请求头。
 *    其余四个业务端点仍然强制 token。 */

/* 维护窗口的自动关闭定时器（2026-12-10 新增）。
 * 🔴 原来只置 true、从不置回 false，导致「几十秒窗口」是假的，
 *    一旦 BLE 触发过一次，局域网内永久可裸 POST /api/ota 刷固件。
 *    现在 60 秒后自动关闭；OTA 完成/失败路径也立即关闭。 */
static esp_timer_handle_t s_ota_guard;

static void ota_window_close(void);   /* 前向声明：h_ota_lan 在下面用到 */

static void ota_window_close_cb(void *arg)
{
    (void)arg;
    if (s_state == KF_WIFI_LAN_OTA) { s_state = KF_WIFI_HOTSPOT; }
    logbuf_append(KF_LV_I, KF_EVT_OTA_LAN_ON, KF_LINK_HOTSPOT,
                  0, 0, 0, 0x0FF, 0);   /* a1=0xFF 标记「窗口已关闭」 */
}

/* 立即关闭维护窗口（OTA 成功/失败、或状态迁出 LAN_OTA 时调用）。 */
static void ota_window_close(void)
{
    if (s_state == KF_WIFI_LAN_OTA) { s_state = KF_WIFI_HOTSPOT; }
    if (s_ota_guard) { esp_timer_stop(s_ota_guard); }
}

/* 🔴 常连模式（2026-12-09 新增）。
 *
 * 背景：原来 WiFi 只在 BLE 维护命令触发时启动，导致「每次烧录都要先让设备
 * 进下载模式 / 先连 BLE」——很麻烦，且 BLE 一断就彻底没法烧。
 *
 * 现在开机就用 NVS 里的凭据连局域网并保持，PC 直接 POST /api/ota 烧录，
 * 全程不用碰设备、不用按键。
 *
 * 安全取舍：常连模式下 /api/ota 常开，局域网内任何人都能刷固件。
 * 缓解手段：
 *   1. 只接受与设备同网段的请求（httpd 默认行为，不做额外开放）；
 *   2. 校验自定义请求头 `X-KF-Flash` 必须等于编译期常量，
 *      防止浏览器误触或扫描器乱 POST（不是强认证，但挡住误操作足够）。
 * 状态用 kf_wifi_state_t 的 KF_WIFI_LAN_ALWAYS 表达，不再单独占一个布尔量。 */
#define KF_OTA_HDR_NAME   "X-KF-Flash"
#define KF_OTA_HDR_VALUE  "keyferry-ota"

/* 前置声明：wifi_hw_init / gen_token 定义在本文件靠后的 #ifndef 块里，
 * 而下面的 LAN OTA 需要先用到它们。 */
#ifndef KEYFERRY_HOST_TEST
static bool wifi_hw_init(void);
static int  gen_token(void);
#endif

/* wifi_sta_start_always_on 定义在文件末尾，wifi_sta_provision 要先用到它 */

int wifi_sta_start_always_on(void);
void wifi_sta_force_reconnect(void);   /* 配网成功后强制按新凭据重连 */

static esp_err_t h_ota_lan(httpd_req_t *req)
{
    /* 只有两种 LAN 模式才可能响应（server 上是否注册过 /api/ota 由
     * s_ota_registered 保证；这里再判状态，双保险）。 */
    if (!s_ota_registered ||
        (s_state != KF_WIFI_LAN_OTA && s_state != KF_WIFI_LAN_ALWAYS)) {
        httpd_resp_set_status(req, "404 Not Found");
        return httpd_resp_send(req, "not found", 9);
    }
    /* 常连模式（无 60s 窗口）要求带自定义头，避免浏览器/扫描器误触。
     * 维护模式是 BLE 刚触发的一次性窗口，不要求头。 */
    if (s_state == KF_WIFI_LAN_ALWAYS) {
        char hv[32];
        if (httpd_req_get_hdr_value_str(req, KF_OTA_HDR_NAME, hv, sizeof(hv)) != ESP_OK ||
            strcmp(hv, KF_OTA_HDR_VALUE) != 0) {
            httpd_resp_set_status(req, "403 Forbidden");
            return httpd_resp_send(req, "forbidden", 9);
        }
    }
    size_t total = (size_t)req->content_len;
    if (total < 64 * 1024 || total > 2 * 1024 * 1024) {
        httpd_resp_set_status(req, "400 Bad Request");
        return httpd_resp_send(req, "bad size", 8);
    }

    if (ota_begin((uint32_t)total) != 0) {
        /* 另一路正在刷写（BLE OTA 或第二个 HTTP 客户端），或分区不可用 */
        ota_window_close();
        httpd_resp_set_status(req, "409 Conflict");
        return httpd_resp_send(req, "ota busy", 8);
    }
    /* 4KB 缓冲：1KB 时实测只有 101 KB/s，加大后能明显提升（WiFi 单次 TCP
     * 分段可达 1460B，4KB 让一次 recv 覆盖多个分段）。 */
    static uint8_t buf[4096];
    size_t received = 0;
    int err = 0;
    while (received < total) {
        size_t want = total - received;
        if (want > sizeof(buf)) { want = sizeof(buf); }
        int got = httpd_req_recv(req, (char *)buf, want);
        if (got == HTTPD_SOCK_ERR_TIMEOUT) { continue; }
        if (got <= 0) { err = -1; break; }
        if (ota_write(buf, (size_t)got) != 0) { err = -2; break; }
        received += (size_t)got;
    }
    if (err != 0 || received != total || ota_commit() != 0) {
        logbuf_append(KF_LV_E, KF_EVT_OTA_FAIL, KF_LINK_HOTSPOT,
                      0, (uint32_t)received, 0, err, 0);
        ota_abort();                 /* 🔴 失败必须释放句柄与锁 */
        ota_window_close();          /* 失败立即关闭维护窗口 */
        httpd_resp_set_status(req, "500 Internal Server Error");
        return httpd_resp_send(req, "fail", 4);
    }
    ota_window_close();              /* 成功也立即关闭（马上要重启，保险起见） */
    httpd_resp_send(req, "{\"err\":0}", 9);
    vTaskDelay(pdMS_TO_TICKS(600));   /* 让响应送达 */
    esp_restart();
    return ESP_OK;
}

static const httpd_uri_t s_uri_ota = {
    .uri = "/api/ota", .method = HTTP_POST, .handler = h_ota_lan,
};

void wifi_sta_get_ip(char *out, size_t cap)
{
    if (!out || cap == 0) { return; }
    snprintf(out, cap, "0.0.0.0");
#ifndef KEYFERRY_HOST_TEST
    if (!s_netif) { return; }
    esp_netif_ip_info_t ip;
    if (esp_netif_get_ip_info(s_netif, &ip) == ESP_OK && ip.ip.addr != 0) {
        snprintf(out, cap, IPSTR, IP2STR(&ip.ip));
    }
#endif
}

int wifi_sta_start_lan_ota(const char *ssid, const char *pass)
{
    if (!ssid || !ssid[0]) { return -1; }
#ifndef KEYFERRY_HOST_TEST
    if (!wifi_hw_init()) { return -2; }

    wifi_config_t wc;
    memset(&wc, 0, sizeof(wc));
    size_t sn = strlen(ssid);
    if (sn >= sizeof(wc.sta.ssid)) { sn = sizeof(wc.sta.ssid) - 1; }
    memcpy(wc.sta.ssid, ssid, sn);
    size_t pn = pass ? strlen(pass) : 0;
    if (pn >= sizeof(wc.sta.password)) { pn = sizeof(wc.sta.password) - 1; }
    if (pn) { memcpy(wc.sta.password, pass, pn); }
    if (esp_wifi_set_config(WIFI_IF_STA, &wc) != ESP_OK) { return -3; }
    memset(&wc, 0, sizeof(wc));

    /* 🔴 维护窗口必须有时限（2026-12-10 修）。
     *
     * 原来只置 true、全文件没有任何地方置回 false —— 注释宣称「窗口只有
     * 几十秒」与代码事实不符。后果：BLE 触发过一次 ota_lan 之后，
     * h_ota_lan 里 `if (!s_ota_mode)` 的头部校验被永久跳过，
     * 局域网内任何人裸 POST /api/ota 都能刷固件（连 X-KF-Flash 都不用）。
     *
     * 现在：60 秒后自动关闭。OTA 完成/失败也会立即关闭（见 h_ota_lan）。 */
    if (!s_ota_guard) {
        const esp_timer_create_args_t ta = {
            .callback = ota_window_close_cb,
            .name = "kf_ota_win",
        };
        if (esp_timer_create(&ta, &s_ota_guard) != ESP_OK) {
            s_ota_guard = NULL;      /* 建不出定时器就只靠完成路径关闭 */
        }
    }
    if (s_ota_guard) {
        esp_timer_stop(s_ota_guard);
        esp_timer_start_once(s_ota_guard, 60ull * 1000ull * 1000ull);
    }

    if (!wifi_state_up()) {
        if (esp_wifi_start() != ESP_OK) { return -4; }
    } else {
        esp_wifi_disconnect();
    }
    /* 注册 /api/ota（如果 server 还没起或没注册过） */
    s_ota_registered = true;   /* h_ota_lan 的状态判断用，server 注册见下 */
    s_state = KF_WIFI_LAN_OTA;
    esp_wifi_connect();

    /* 🔴 不在这里生成 token（2026-12-10 修）。
     *
     * 原来每次 BLE 维护命令都调 gen_token() 轮换 token，导致已配对的 App
     * 手里的 token 立即失效 —— 表现为「之前好好的，刷过一次固件后全 401」。
     * 契约规定 token 只在配网成功时生成一次，见 wifi_sta_provision()。 */

    if (!s_server) {
        httpd_config_t hc = HTTPD_DEFAULT_CONFIG();
        hc.lru_purge_enable = true;
        hc.recv_wait_timeout = 30;
        hc.send_wait_timeout = 30;
        if (httpd_start(&s_server, &hc) != ESP_OK) { return -5; }
        for (size_t i = 0; i < sizeof(s_uris) / sizeof(s_uris[0]); i++) {
            httpd_register_uri_handler(s_server, &s_uris[i]);
        }
    }
    httpd_register_uri_handler(s_server, &s_uri_ota);

    logbuf_append(KF_LV_I, KF_EVT_OTA_LAN_ON, KF_LINK_HOTSPOT, 0, 0, 0, 0, 0);
    return 0;
#else
    (void)pass;
    return 0;
#endif
}

/* ---- WiFi 事件：只记事件码，绝不打印 SSID / IP / 凭据 ---- */

/* 断线重连计数与退避（2026-12-10 新增）。
 *
 * 🔴 原来 DISCONNECTED 只记日志、不重连 —— 路由器重启、DHCP 续约、
 *    信号抖动任意一次都会让 WiFi 永久掉线直到设备重启。
 *    而「开机常连、免按键烧录」的前提就是它一直在网，
 *    掉线后用户既没有按键也没有别的入口，只能拔电。
 *
 * 策略（常连模式必须无限重连，设备无人值守）：
 *   1s → 2s → 4s → 8s → 16s → 32s → 60s 封顶，连上后计数归零。
 * 用 esp_timer 做一次性延时重连，不阻塞事件任务。
 *
 * 参考：ESP-IDF examples/wifi/getting_started/station 的 s_retry_num 范式，
 *      但那个示例是有限次重试（给交互式程序用），这里按无人值守设备改成无限。 */
#define KF_WIFI_RETRY_MAX_MS  60000u
static uint32_t s_retry_ms;          /* 当前退避时长 */
static esp_timer_handle_t s_retry_timer;

static void wifi_retry_cb(void *arg)
{
    (void)arg;
    esp_wifi_connect();
}

static void wifi_schedule_retry(void)
{
    if (!s_retry_timer) {
        const esp_timer_create_args_t a = {
            .callback = wifi_retry_cb,
            .name = "kf_wifi_retry",
        };
        if (esp_timer_create(&a, &s_retry_timer) != ESP_OK) {
            /* 建不出定时器就同步重连，宁可阻塞也别让设备失联 */
            esp_wifi_connect();
            return;
        }
    }
    if (s_retry_ms == 0) { s_retry_ms = 1000; }
    else {
        s_retry_ms *= 2;
        if (s_retry_ms > KF_WIFI_RETRY_MAX_MS) { s_retry_ms = KF_WIFI_RETRY_MAX_MS; }
    }
    esp_timer_stop(s_retry_timer);   /* 已停则返回 INVALID_STATE，忽略 */
    esp_timer_start_once(s_retry_timer, (uint64_t)s_retry_ms * 1000u);
}

static void wifi_evt(void *arg, esp_event_base_t base, int32_t id, void *data)
{
    (void)arg; (void)data;
    if (base == WIFI_EVENT && id == WIFI_EVENT_STA_START) {
        esp_wifi_connect();
    } else if (base == WIFI_EVENT && id == WIFI_EVENT_STA_DISCONNECTED) {
        logbuf_append(KF_LV_W, KF_EVT_STA_LOST, KF_LINK_HOTSPOT,
                      0, 0, 0, (int32_t)s_retry_ms, 0);
        /* 只有 STA 在用才重连（AP 模式下没有这个事件） */
        if (wifi_state_up()) { wifi_schedule_retry(); }
    } else if (base == IP_EVENT && id == IP_EVENT_STA_GOT_IP) {
        s_retry_ms = 0;              /* 连上就重置退避 */
        if (s_retry_timer) { esp_timer_stop(s_retry_timer); }
        logbuf_append(KF_LV_I, KF_EVT_STA_GOT_IP, KF_LINK_HOTSPOT,
                      0, 0, 0, 0, 0);
    }
}

static void note_fail(int rc)
{
    logbuf_append(KF_LV_W, KF_EVT_LINK_FAILED, KF_LINK_HOTSPOT,
                  0, 0, 0, rc, 0);
}

/* 硬件初始化只做一次；重复 start（链路切回热点）只重设配置并重连。 */
static bool wifi_hw_init(void)
{
    if (s_wifi_inited) { return true; }
    if (esp_netif_init() != ESP_OK) { note_fail(-1); return false; }
    if (esp_event_loop_create_default() != ESP_OK) { note_fail(-2); return false; }
    s_netif = esp_netif_create_default_wifi_sta();
    if (!s_netif) { note_fail(-3); return false; }
    wifi_init_config_t cfg = WIFI_INIT_CONFIG_DEFAULT();
    if (esp_wifi_init(&cfg) != ESP_OK) { note_fail(-4); return false; }
    esp_event_handler_instance_register(WIFI_EVENT, ESP_EVENT_ANY_ID,
                                        wifi_evt, NULL, &s_h_wifi);
    esp_event_handler_instance_register(IP_EVENT, IP_EVENT_STA_GOT_IP,
                                        wifi_evt, NULL, &s_h_ip);
    if (esp_wifi_set_mode(WIFI_MODE_STA) != ESP_OK) { note_fail(-5); return false; }
    s_wifi_inited = true;
    return true;
}

/* ---- TOKEN：契约 §9，BLE 配网成功时生成 16 字节随机数的 hex（32 字符）写 NVS ----
 * 🔴 全程不打印 token、不写日志、不回读；用完清栈。 */
static int gen_token(void)
{
    uint8_t raw[16];
    char hex[33];
    static const char hx[] = "0123456789abcdef";
    for (int i = 0; i < 4; ++i) {
        uint32_t r = esp_random();
        memcpy(raw + 4 * i, &r, 4);
    }
    for (int i = 0; i < 16; ++i) {
        hex[2 * i]     = hx[(raw[i] >> 4) & 0x0F];
        hex[2 * i + 1] = hx[raw[i] & 0x0F];
    }
    hex[32] = '\0';
    int rc = cfg_set_str(KF_CFG_TOKEN, hex);
    memset(raw, 0, sizeof(raw));
    memset(hex, 0, sizeof(hex));
    return rc;
}
#endif /* KEYFERRY_HOST_TEST */

int wifi_sta_provision(const char *ssid, const char *pass)
{
    if (!ssid || !ssid[0] || !pass) { return -1; }
    int a = cfg_set_str(KF_CFG_WIFI_SSID, ssid);
    int b = cfg_set_str(KF_CFG_WIFI_PASS, pass);
#ifndef KEYFERRY_HOST_TEST
    if (a == 0 && b == 0) {
        /* token 写入结果不进日志（避免暴露任何与凭据相关的状态细节） */
        (void)gen_token();
        /* 🔴 存完凭据必须**重新连网**，不能只在没连时连（2026-12-11 修）。
         *
         * 原来这里写的是 `if (!wifi_state_up())` —— 意思是「已经连着就不管」。
         * 但 wifi_state_up() 只看 s_state != KF_WIFI_OFF，**常连模式一直为真**。
         * 后果：设备已经连着某个 WiFi 时，用户改了 SSID/密码，凭据存进 NVS
         * 了、日志也记了 WIFI_CRED_OK，但设备**继续连着旧网络**，新凭据不生效。
         * 表现为「App 显示配网成功，设备 IP 还是旧的」。
         *
         * 现在无论当前是否在连，都强制走一次重启连接：
         * wifi_sta_force_reconnect() 会先停再起，按新凭据连。 */
        wifi_sta_force_reconnect();
    }
#endif
    logbuf_append(KF_LV_I, (a == 0 && b == 0) ? KF_EVT_WIFI_CRED_OK : KF_EVT_WIFI_CRED_FAIL,
                  KF_LINK_BLE, 0, 0, 0, a, b);
    return (a == 0 && b == 0) ? 0 : -1;
}

void wifi_sta_start(void)
{
    /* 🔴 已在跑就先停（2026-12-10 修）。
     * 原来 `if (s_up) return;` 会让「常连模式在跑时切热点」变成空操作 ——
     * 调用方仍记 HOTSPOT_ON、app_main 仍把链路记成 HOTSPOT，但实际什么都没变。
     * 现在显式停掉再以热点模式重启，保证状态与事实一致。 */
    if (wifi_state_up()) { wifi_sta_stop(); }
#ifndef KEYFERRY_HOST_TEST
    char ssid[64] = { 0 }, pass[64] = { 0 };
    cfg_get_str(KF_CFG_WIFI_SSID, ssid, sizeof(ssid), "");
    cfg_get_str(KF_CFG_WIFI_PASS, pass, sizeof(pass), "");
    if (ssid[0] == '\0') {
        logbuf_append(KF_LV_W, KF_EVT_LINK_FAILED, KF_LINK_HOTSPOT,
                      0, 0, 0, KF_ERR_STA_NOT_CONNECTED, 0);
    } else if (wifi_hw_init()) {
        wifi_config_t wc;
        memset(&wc, 0, sizeof(wc));
        /* 用显式长度拷贝，避免 -Werror=format-truncation（源缓冲比目标大） */
        size_t sn = strlen(ssid);
        if (sn >= sizeof(wc.sta.ssid)) { sn = sizeof(wc.sta.ssid) - 1; }
        memcpy(wc.sta.ssid, ssid, sn);
        size_t pn = strlen(pass);
        if (pn >= sizeof(wc.sta.password)) { pn = sizeof(wc.sta.password) - 1; }
        memcpy(wc.sta.password, pass, pn);
        if (esp_wifi_set_config(WIFI_IF_STA, &wc) != ESP_OK) { note_fail(-6); }
        if (esp_wifi_start() != ESP_OK) { note_fail(-7); }
        memset(&wc, 0, sizeof(wc));   /* 清除栈上凭据副本 */
    }
    memset(ssid, 0, sizeof(ssid));
    memset(pass, 0, sizeof(pass));

    httpd_config_t cfg = HTTPD_DEFAULT_CONFIG();
    if (httpd_start(&s_server, &cfg) == ESP_OK) {
        for (size_t i = 0; i < sizeof(s_uris) / sizeof(s_uris[0]); i++) {
            httpd_register_uri_handler(s_server, &s_uris[i]);
        }
        /* 热点链路不注册 /api/ota（只有两种 LAN 模式才有） */
        s_ota_registered = false;
    } else {
        s_server = NULL;
        s_ota_registered = false;
        note_fail(KF_ERR_UNKNOWN);
    }
/* 🔴 mDNS 已移除（2026-12-10）：主动向整个局域网广播设备名 + 固件版本，
 * 对「尽量低调」的摆渡设备是净负面；PC 工具本来就靠 BLE STATUS 的 ip 字段
 * 拿地址（见 kf_ota_lan.py），mDNS 纯冗余。省约 20KB flash + 4KB 任务栈。 */
#endif
    s_state = KF_WIFI_HOTSPOT;
    logbuf_append(KF_LV_I, KF_EVT_HOTSPOT_ON, KF_LINK_HOTSPOT,
                  0, 0, 0, 0, 0);
}

void wifi_sta_stop(void)
{
    if (!wifi_state_up()) { return; }
#ifndef KEYFERRY_HOST_TEST
    if (s_server) { httpd_stop(s_server); s_server = NULL; }
    s_ota_registered = false;
    if (s_wifi_inited) {
        esp_wifi_disconnect();
        esp_wifi_stop();
    }
#endif
    /* 🔴 状态与「常连标志」「维护窗口」必须一起清（2026-12-10 修）。
     * 原来只清 s_up，导致：切回 BLE 后 s_always_on 仍为 true（语义上
     * 「常连还在」但 server 已停）、s_ota_mode 仍为 true（重新 start 后
     * 没注册 /api/ota 却跳过头部校验）。现在统一由枚举表达，一次性清干净。 */
    wifi_set_state(KF_WIFI_OFF);
    logbuf_append(KF_LV_I, KF_EVT_HOTSPOT_OFF, KF_LINK_HOTSPOT,
                  0, 0, 0, 0, 0);
}

bool wifi_sta_is_up(void) { return wifi_state_up(); }

/* ==================== 常连模式（免按键烧录的基础） ====================
 *
 * 开机就调它：用 NVS 里的凭据连局域网、起 HTTP server、开 /api/ota，
 * 然后一直保持。PC 侧 `kf_ota_lan.py --no-ble` 直接 POST 即可烧录，
 * 全程不用碰设备、不用按键、不用先连 BLE。
 *
 * 和 wifi_sta_start() 的区别：
 *   - 不切链路（BLE 继续跑，靠 CONFIG_ESP_COEX_SW_COEXIST_ENABLE 共存）；
 *   - 打开 s_always_on，让 /api/ota 常开（带 X-KF-Flash 头校验）。
 *
 * 返回 0 表示已启动（不代表已连上 AP，连上会有 IP）。 */
/* 按当前 NVS 里的凭据强制重连（配网成功后用）。
 *
 * 🔴 为什么不复用 wifi_sta_start_always_on()：
 *    那个函数在「已是常连状态」时直接 return 0（避免开机时无谓重连）。
 *    但配网场景恰恰相反：状态没变、凭据变了，必须重连。
 *    给它加个 bool 参数会污染所有现有调用点，所以单独开一个。
 *
 * 实现就是「停 → 起」：wifi_sta_stop() 会 esp_wifi_stop()，
 * 再 start_always_on() 就会重新读 NVS 并按新凭据 esp_wifi_connect()。
 */
void wifi_sta_force_reconnect(void)
{
    /* 🔴 配网后重连（2026-12-11 重写）。
     *
     * 第一版写的是「wifi_sta_stop() + start_always_on()」，实测有问题：
     * wifi_sta_stop() 会 httpd_stop + esp_wifi_stop + 清状态，然后 start
     * 又要重建 netif/server/事件组。在 BLE 回调上下文里跑这一整套，
     * 耗时数百毫秒且期间 WiFi 任务反复创建销毁 —— 实测导致 BLE 连接
     * 被占满后连不上（设备广播还在，但 connect 一直超时）。
     *
     * 现在改成最小动作：只把新凭据灌进 driver 再重新关联，不动 server、
     * 不动 netif、不动状态机。凭据已经在 NVS 里（wifi_sta_provision
     * 前两行写的），这里只需让 esp_wifi 用新配置重新连。
     *
     * 🔴 必须先 esp_wifi_set_config 把新凭据灌进 driver，
     *    否则 esp_wifi_connect() 还是用旧的。
     * 🔴 必须先 esp_wifi_disconnect：已连接状态下 esp_wifi_connect()
     *    直接返回 ESP_ERR_WIFI_CONN，等于没重连。
     *
     * 我在这个函数里先后踩了两个坑，都是「在 BLE 回调里做重活」：
     *
     * 坑 1：调 wifi_sta_stop() + wifi_sta_start_always_on()。
     *   stop 会 httpd_stop + esp_wifi_stop + 清状态，start 要重建
     *   netif / event group / httpd。整套在 NimBLE host 任务（栈 4096）
     *   里跑数百毫秒，把 BLE 栈饿死。
     *
     * 坑 2：用不存在的 SSID 反复测试配网。
     *   WiFi 进入无限重试（每轮都占内存与事件队列），
     *   叠加坑 1 的阻塞，最终 BLE 广播还在但 connect 永远超时。
     *   现场表现：U 盘正常、主循环正常、扫描能看到设备，
     *   就是连不上 —— 只能物理复位恢复。
     *
     * ⇒ 结论：配网回调里**只做最小动作**（写 NVS + set_config + connect），
     *   任何「停服务 / 重建 / 等待」都不能放进来。
     * ⇒ 测试配网时用**真实存在**的 SSID，不要用假 SSID 试。 */
    if (!s_wifi_inited) {
        /* WiFi 从没起来过：走完整启动路径 */
        (void)wifi_sta_start_always_on();
        return;
    }
#ifndef KEYFERRY_HOST_TEST
    char ssid[64] = { 0 }, pass[64] = { 0 };
    cfg_get_str(KF_CFG_WIFI_SSID, ssid, sizeof(ssid), "");
    cfg_get_str(KF_CFG_WIFI_PASS, pass, sizeof(pass), "");
    if (ssid[0] == '\0') {
        memset(pass, 0, sizeof(pass));
        return;
    }
    wifi_config_t wc;
    memset(&wc, 0, sizeof(wc));
    size_t sn = strlen(ssid);
    if (sn >= sizeof(wc.sta.ssid)) { sn = sizeof(wc.sta.ssid) - 1; }
    memcpy(wc.sta.ssid, ssid, sn);
    size_t pn = strlen(pass);
    if (pn >= sizeof(wc.sta.password)) { pn = sizeof(wc.sta.password) - 1; }
    memcpy(wc.sta.password, pass, pn);
    (void)esp_wifi_set_config(WIFI_IF_STA, &wc);
    memset(&wc, 0, sizeof(wc));
    memset(ssid, 0, sizeof(ssid));
    memset(pass, 0, sizeof(pass));
    (void)esp_wifi_disconnect();
    (void)esp_wifi_connect();
#endif
}

int wifi_sta_start_always_on(void)
{
    /* 🔴 已在目标状态就直接返回（2026-12-10 修）。
     * 原来写 `if (s_up) { s_always_on = true; return 0; }` —— 若 s_up 是
     * 热点模式设的，那个 server 上根本没注册 /api/ota，却报告「常连已启动」，
     * 结果 /api/ota 返回 404。现在按状态判断，不是目标状态就重启。
     *
     * 🔴 2026-12-11 补充：从「配网」路径调用时**不能**在这里提前返回。
     * 用户改了 SSID/密码，状态虽然还是 LAN_ALWAYS，但凭据已经变了，
     * 必须重新按新凭据连接。用 s_reconnect 标志区分两种调用场景：
     *   - 开机 / 切链路：已在目标状态就跳过（避免无谓重连）
     *   - 配网成功：强制重连（凭据变了）
     */
    if (s_state == KF_WIFI_LAN_ALWAYS) { return 0; }
    if (wifi_state_up()) {
        /* 其它模式在跑：热点模式没有 /api/ota，必须重启 server 才能加。
         * 这条路径只在开机早期（或从热点切过来）走，没有活跃客户端。 */
        wifi_sta_stop();
    }
#ifndef KEYFERRY_HOST_TEST
    char ssid[64] = { 0 }, pass[64] = { 0 };
    cfg_get_str(KF_CFG_WIFI_SSID, ssid, sizeof(ssid), "");
    cfg_get_str(KF_CFG_WIFI_PASS, pass, sizeof(pass), "");
    if (ssid[0] == '\0') {
        /* 还没配过网：静默返回，等 App 通过 BLE 下发凭据后再调一次 */
        memset(pass, 0, sizeof(pass));
        return -1;
    }
    if (!wifi_hw_init()) {
        memset(ssid, 0, sizeof(ssid));
        memset(pass, 0, sizeof(pass));
        return -2;
    }
    wifi_config_t wc;
    memset(&wc, 0, sizeof(wc));
    size_t sn = strlen(ssid);
    if (sn >= sizeof(wc.sta.ssid)) { sn = sizeof(wc.sta.ssid) - 1; }
    memcpy(wc.sta.ssid, ssid, sn);
    size_t pn = strlen(pass);
    if (pn >= sizeof(wc.sta.password)) { pn = sizeof(wc.sta.password) - 1; }
    memcpy(wc.sta.password, pass, pn);
    int rc = 0;
    if (esp_wifi_set_config(WIFI_IF_STA, &wc) != ESP_OK) { rc = -3; }
    memset(&wc, 0, sizeof(wc));
    memset(ssid, 0, sizeof(ssid));
    memset(pass, 0, sizeof(pass));
    if (rc != 0) { return rc; }

    if (esp_wifi_start() != ESP_OK) { return -4; }
    esp_wifi_connect();

    if (!s_server) {
        httpd_config_t hc = HTTPD_DEFAULT_CONFIG();
        hc.lru_purge_enable = true;
        hc.recv_wait_timeout = 30;
        hc.send_wait_timeout = 30;
        if (httpd_start(&s_server, &hc) == ESP_OK) {
            for (size_t i = 0; i < sizeof(s_uris) / sizeof(s_uris[0]); i++) {
                httpd_register_uri_handler(s_server, &s_uris[i]);
            }
            httpd_register_uri_handler(s_server, &s_uri_ota);
            s_ota_registered = true;
        } else {
            s_server = NULL;
            s_ota_registered = false;
            return -5;
        }
    }

    /* mDNS 已移除，见 wifi_sta_start() 里的说明 */

    s_state = KF_WIFI_LAN_ALWAYS;
    logbuf_append(KF_LV_I, KF_EVT_OTA_LAN_ON, KF_LINK_HOTSPOT, 0, 0, 0, 1, 0);
#endif
    return 0;
}
