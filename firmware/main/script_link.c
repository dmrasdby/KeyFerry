/* 脚本模式（方案 S：USB CDC 串口）执行器。见 script_link.h。
 *
 * 数据链：手机 --BLE(Mode A 原始 UTF-8)--> 设备 transport(READY)
 *        --CMD {"c":"script"}--> 本模块按 {特殊键} 拆分
 *        --CDC "KF_TXT <len> <seq>\n"+原文--> PC 脚本 (写剪贴板 + Ctrl+V) --CDC "KF_ACK <seq>\n"--> 设备继续
 *        {Ctrl+A} 等特殊键段由设备 HID 直发。
 *
 * 红线：CDC 上只走正文，绝不写日志；日志/事件只记长度/序号。
 */

#include "script_link.h"
#include "protocol.h"
#include "keyseq.h"        /* kf_parse_combo / KF_MOD_* */
#include "transport.h"     /* transport_is_ready / ready_payload / ready_seq / consume_ready */
#include "usb_device.h"    /* usb_device_cdc_write / send_key / flush_hid */

#ifndef KEYFERRY_HOST_TEST

#include <string.h>
#include <stdio.h>
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include "class/cdc/cdc_device.h"

/* ACK 等待上限：PC 写剪贴板 + SendKeys 一般 <300ms，8s 足够，超时也不死等。 */
#define KF_SCRIPT_ACK_TIMEOUT_MS 8000u

/* 把一段文本按 KF_TXT 帧发给 PC，并等 PC 回 KF_ACK <seq>。
 * 帧格式：ASCII 头 "KF_TXT <n> <seq>\n" + n 字节原始 UTF-8（长度定界，正文里的换行也安全）。 */
static void script_send_text(const uint8_t *p, size_t n, uint32_t seq)
{
    if (n == 0) { return; }
    char hdr[48];
    int h = snprintf(hdr, sizeof(hdr), "KF_TXT %u %u\n", (unsigned)n, (unsigned)seq);
    if (h > 0) { usb_device_cdc_write(hdr, (uint32_t)h); }
    usb_device_cdc_write(p, (uint32_t)n);

    /* 读 CDC 回来的行，找 "KF_ACK <seq>" */
    char line[64];
    int  li = 0;
    uint32_t waited = 0;
    while (waited < KF_SCRIPT_ACK_TIMEOUT_MS) {
        while (tud_cdc_available()) {
            char c;
            if (tud_cdc_read(&c, 1) != 1) { break; }
            if (c == '\n') {
                line[li] = '\0';
                if (strncmp(line, "KF_ACK", 6) == 0) { return; }
                li = 0;
            } else if (c != '\r') {
                if (li < (int)sizeof(line) - 1) { line[li++] = c; }
            }
        }
        vTaskDelay(pdMS_TO_TICKS(10));
        waited += 10;
    }
}

/* 8KB 静态缓冲：避免把 payload 放在任务栈上（4096 栈放不下），也避免 READY 载荷被新帧覆盖。 */
static uint8_t s_buf[KF_CONTENT_MAX_LEN_DEFAULT];

static void script_task(void *arg)
{
    (void)arg;
    size_t len = 0;
    const uint8_t *src = transport_ready_payload(&len);
    uint32_t seq = transport_ready_seq();
    if (!src || len == 0 || len > sizeof(s_buf)) {
        transport_consume_ready(seq);
        vTaskDelete(NULL);
        return;
    }
    memcpy(s_buf, src, len);

    size_t i = 0, seg = 0;
    while (i < len) {
        if (s_buf[i] == '{') {
            size_t close = i + 1;
            while (close < len && s_buf[close] != '}' && (close - i) <= 25) { close++; }
            if (close < len && s_buf[close] == '}') {
                char nm[32];
                size_t nl = close - i - 1;
                if (nl < sizeof(nm)) {
                    memcpy(nm, &s_buf[i + 1], nl);
                    nm[nl] = '\0';
                    uint8_t mod = 0, key = 0;
                    if (kf_parse_combo(nm, &mod, &key)) {
                        /* 先把前面累积的文本段贴完，再发这个特殊键，保证顺序 */
                        if (i > seg) { script_send_text(&s_buf[seg], i - seg, seq); }
                        usb_device_send_key(mod, key);
                        vTaskDelay(pdMS_TO_TICKS(30));
                        i = close + 1;
                        seg = i;
                        continue;
                    }
                }
            }
        }
        i++;
    }
    if (len > seg) { script_send_text(&s_buf[seg], len - seg, seq); }

    usb_device_flush_hid();
    transport_consume_ready(seq);
    vTaskDelete(NULL);
}

int script_run(void)
{
    if (!transport_is_ready()) { return -1; }
    BaseType_t ok = xTaskCreate(script_task, "kf_script", 4096, NULL, 5, NULL);
    return ok == pdPASS ? 0 : -1;
}

#else  /* KEYFERRY_HOST_TEST */

int script_run(void) { return 0; }

#endif
