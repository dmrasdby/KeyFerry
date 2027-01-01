#include "logbuf.h"

#include <stdio.h>
#include <inttypes.h>
#include <string.h>
#include <stdlib.h>

/* 契约 §6 静态检查规则（三端共同红线）：日志构造调用里不得出现
 * text / content / payload / title / wifi_pass / token 作为字段名或实参。
 * 本文件所有日志函数签名只含白名单字段（ts/lv/code/link/seq/len/ms/a1/a2），
 * link 与 lv 用枚举而非字符串，记录体不含任何字符数组。
 * 下面静态断言把记录体大小锁死：一旦有人往里塞正文或凭据缓冲区，立即编译失败。 */
#if defined(__STDC_VERSION__) && __STDC_VERSION__ >= 201112L
_Static_assert(sizeof(kf_log_record_t) <= 32,
               "契约 §6 红线：日志记录只允许 9 个白名单字段，不得新增正文或凭据缓冲区");
#endif
typedef char kf_logbuf_record_guard[(sizeof(kf_log_record_t) <= 32) ? 1 : -1];

/* ==================== 纯逻辑：平台无关，固件与 host 单测共用 ==================== */

const char *kf_level_to_str(uint8_t lv)
{
    switch (lv) {
        case KF_LV_I: return "I";
        case KF_LV_W: return "W";
        case KF_LV_E: return "E";
        default:      return "I";
    }
}

const char *kf_link_to_str(uint8_t link)
{
    switch (link) {
        case KF_LINK_BLE:     return KF_LINK_STR_BLE;
        case KF_LINK_HOTSPOT: return KF_LINK_STR_HOTSPOT;
        case KF_LINK_APP:     return KF_LINK_STR_APP;
        case KF_LINK_FW:      return KF_LINK_STR_FW;
        default:              return KF_LINK_STR_FW;
    }
}

size_t kf_ring_next(size_t pos, size_t step, size_t cap)
{
    if (cap == 0) return 0;
    return (pos + (step % cap)) % cap;
}

void kf_ring_init(kf_ring_t *r, uint8_t *buf, size_t cap)
{
    if (!r) return;
    r->buf = buf;
    r->cap = cap;
    r->head = 0;
    r->count = 0;
    r->dropped = 0;
}

void kf_ring_push(kf_ring_t *r, const uint8_t *data, size_t n)
{
    if (!r || !r->buf || r->cap == 0 || !data) return;
    for (size_t i = 0; i < n; ++i) {
        r->buf[r->head] = data[i];
        r->head = kf_ring_next(r->head, 1, r->cap);
        if (r->count < r->cap) {
            r->count++;
        } else {
            /* 环形覆盖最旧：只累计被挤掉的字节数，不搬移、不扩容，保证 O(1) 写入 */
            r->dropped++;
        }
    }
}

size_t kf_ring_snapshot(const kf_ring_t *r, uint8_t *out, size_t outsz)
{
    if (!r || !r->buf || !out || r->cap == 0) return 0;
    size_t valid = (r->count < r->cap) ? r->count : r->cap;
    if (valid > outsz) return 0;  /* 明确失败，不静默截断（契约 §0.6 精神） */
    /* 未覆盖过时数据从 0 开始；覆盖过之后最旧字节就在 head 处 */
    size_t start = (r->count < r->cap) ? 0 : r->head;
    for (size_t i = 0; i < valid; ++i) {
        out[i] = r->buf[kf_ring_next(start, i, r->cap)];
    }
    return valid;
}

size_t kf_log_format_jsonl(const kf_log_record_t *rec, char *out, size_t outsz)
{
    if (!rec || !out || outsz == 0) return 0;
    int n = snprintf(out, outsz,
        "{\"ts\":%" PRIu32 ",\"lv\":\"%s\",\"code\":%u,\"link\":\"%s\","
        "\"seq\":%" PRIu32 ",\"len\":%" PRIu32 ",\"ms\":%" PRIu32 ","
        "\"a1\":%" PRId32 ",\"a2\":%" PRId32 "}\n",
        rec->ts, kf_level_to_str(rec->lv), (unsigned)rec->code,
        kf_link_to_str(rec->link), rec->seq, rec->len, rec->ms,
        rec->a1, rec->a2);
    if (n < 0 || (size_t)n >= outsz) return 0;  /* 缓冲不足不给半行 */
    return (size_t)n;
}

/* ==================== IDF 侧：PSRAM 环缓冲 ==================== */
#ifndef KEYFERRY_HOST_TEST

#include "esp_heap_caps.h"
#include "esp_timer.h"
#include "esp_log.h"
#include "freertos/FreeRTOS.h"
#include "freertos/semphr.h"
#include "event_codes.h"

static const char *TAG = "logbuf";
static kf_ring_t        s_ring;
static SemaphoreHandle_t s_lock;

/* 🔴 已删除「裸分区环形落盘」（2026-12-10）。
 *
 * 原实现把每条 JSONL 也写进 logs 分区，号称「掉电保留」。但审查发现：
 *   1. logbuf_export_since() 只读 PSRAM 环（kf_ring_snapshot），
 *      全文件没有任何 esp_partition_read() —— 掉电重启后日志根本读不回来；
 *   2. logbuf_init() 每次开机把写指针归零，就算将来补读回也会被覆盖；
 *   3. 无记录头/CRC，跨分区回卷时一条记录会被劈成两半，无法重新同步；
 *   4. esp_partition_erase_range() 的返回值被丢弃，写失败完全无感。
 *
 * 于是这些 flash 写入只产生代价、零收益：
 *   - 磨损 + 延迟；
 *   - 🔴 更严重：logbuf_append() 被 tud_hid_set_report_cb()、tud_sof_cb()、
 *     NimBLE GATT 回调调用，在 S3 上擦除期间 flash cache 冻结、tud_task
 *     停摆数十毫秒 → 已入队的 HID 报告可能被清掉，这是「末尾丢字」的
 *     嫌疑之一（见 usb_device.c 的 hid_wait_ready 说明）。
 *
 * 取舍：日志本来就不记正文（红线），价值集中在「运行期间诊断」，
 * PSRAM 环（32KB）已足够。掉电保留不做 —— 要做的话正确方案是用
 * esp_littlefs 挂成文件系统（自带掉电一致性与磨损均衡），而不是手写环形。
 * logs 分区仍保留在分区表里（改分区表要整片 USB 重烧），暂不占用。 */

void logbuf_init(void)
{
    s_lock = xSemaphoreCreateMutex();
    uint8_t *mem = (uint8_t *)heap_caps_malloc(KF_LOG_RING_PSRAM_SIZE, MALLOC_CAP_SPIRAM);
    if (!mem) {
        /* PSRAM 分配失败时退回片内，功能不降级，只是少一点可用内存 */
        mem = (uint8_t *)heap_caps_malloc(KF_LOG_RING_PSRAM_SIZE, MALLOC_CAP_8BIT);
    }
    kf_ring_init(&s_ring, mem, mem ? KF_LOG_RING_PSRAM_SIZE : 0);
    if (!mem) { ESP_LOGW(TAG, "日志环分配失败，日志功能关闭"); }
    logbuf_append(KF_LV_I, KF_EVT_GENERIC_ERROR, KF_LINK_FW, 0, 0, 0, 0, 0);
}

static uint32_t logbuf_now_ms(void)
{
    return (uint32_t)(esp_timer_get_time() / 1000);
}

void logbuf_append(uint8_t lv, uint16_t code, uint8_t link,
                   uint32_t seq, uint32_t len, uint32_t ms,
                   int32_t a1, int32_t a2)
{
    kf_log_record_t rec = {
        .ts = logbuf_now_ms(), .code = code, .seq = seq, .len = len,
        .ms = ms, .a1 = a1, .a2 = a2, .lv = lv, .link = link,
    };
    char line[160];
    size_t n = kf_log_format_jsonl(&rec, line, sizeof(line));
    if (n == 0) return;

    if (s_lock) xSemaphoreTake(s_lock, portMAX_DELAY);
    kf_ring_push(&s_ring, (const uint8_t *)line, n);
    if (s_lock) xSemaphoreGive(s_lock);
}

size_t logbuf_export_since(uint32_t since_ts, char *out, size_t outsz)
{
    if (!out || outsz == 0) return 0;
    uint8_t *tmp = (uint8_t *)heap_caps_malloc(KF_LOG_RING_PSRAM_SIZE, MALLOC_CAP_8BIT);
    if (!tmp) return 0;
    size_t n = 0;
    if (s_lock) xSemaphoreTake(s_lock, portMAX_DELAY);
    n = kf_ring_snapshot(&s_ring, tmp, KF_LOG_RING_PSRAM_SIZE);
    if (s_lock) xSemaphoreGive(s_lock);

    /* 只按 ts 过滤整行；行内绝不解析正文（本来也没有正文）。
     * 简单实现：逐行拷贝 ts >= since_ts 的行；字段解析用前缀比较，避免引入 JSON 依赖。 */
    size_t w = 0;
    size_t i = 0;
    while (i < n && w < outsz) {
        size_t e = i;
        while (e < n && tmp[e] != '\n') e++;
        if (e < n) e++;
        uint32_t ts = 0;
        if (sscanf((const char *)(tmp + i), "{\"ts\":%" SCNu32, &ts) == 1 && ts >= since_ts) {
            size_t line_len = e - i;
            if (w + line_len > outsz) break;
            memcpy(out + w, tmp + i, line_len);
            w += line_len;
        }
        i = e;
    }
    free(tmp);
    logbuf_append(KF_LV_I, KF_EVT_LOG_EXPORT, KF_LINK_FW, 0, (uint32_t)w, 0, 0, 0);
    return w;
}

/* BLE LOG 特征按 MTU 分片：把一段 JSONL 切成不超过 outsz 的片。 */
size_t logbuf_ble_chunk(const char *jsonl, size_t total, size_t offset,
                        char *out, size_t outsz)
{
    if (!jsonl || !out || offset >= total || outsz == 0) return 0;
    size_t remain = total - offset;
    size_t n = (remain < outsz) ? remain : outsz;
    memcpy(out, jsonl + offset, n);
    return n;
}

#endif /* KEYFERRY_HOST_TEST */
