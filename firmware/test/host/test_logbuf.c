/* 日志环形与 JSONL 字段白名单单测。
 * 🔴 断言格式化结果里绝不出现 text/content/payload/title/wifi_pass/token。 */
#include "logbuf.h"
#include "protocol.h"
#include "event_codes.h"
#include <assert.h>
#include <stdio.h>
#include <string.h>

int main(void)
{
    uint8_t buf[64];
    kf_ring_t r;
    kf_ring_init(&r, buf, sizeof(buf));
    kf_ring_push(&r, (const uint8_t *)"0123456789", 10);
    assert(r.count == 10);
    kf_ring_push(&r, (const uint8_t *)"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789", 62);
    assert(r.count == sizeof(buf));      /* 环形覆盖 */
    assert(r.dropped == 8);
    uint8_t snap[64];
    assert(kf_ring_snapshot(&r, snap, sizeof(snap)) == sizeof(buf));
    assert(kf_ring_snapshot(&r, snap, 10) == 0);  /* 容量不足返回 0，不静默截断 */

    kf_log_record_t rec = {
        .ts = 123456, .code = KF_EVT_ENTER_READY, .seq = 7, .len = 842,
        .ms = 2, .a1 = 0, .a2 = 0, .lv = KF_LV_I, .link = KF_LINK_BLE,
    };
    char line[256];
    size_t n = kf_log_format_jsonl(&rec, line, sizeof(line));
    assert(n > 0 && line[n - 1] == '\n');
    assert(strstr(line, "\"ts\":123456") != NULL);
    assert(strstr(line, "\"code\":3004") != NULL);
    assert(strcmp(kf_link_to_str(KF_LINK_BLE), "ble") == 0);
    assert(strcmp(kf_level_to_str(KF_LV_I), "I") == 0);

    /* 红线：日志字段白名单，绝不出现正文类字段名 */
    static const char *forbidden[] = {
        "text", "content", "payload", "title", "wifi_pass", "token"
    };
    for (size_t i = 0; i < sizeof(forbidden) / sizeof(forbidden[0]); i++) {
        assert(strstr(line, forbidden[i]) == NULL);
    }

    puts("test_logbuf OK");
    return 0;
}
