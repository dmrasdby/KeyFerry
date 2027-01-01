/* 启动编排与链路单选互斥。
 *
 * 边界：ESP32↔电脑永远 USB；手机↔ESP32 只有 BLE 与手机热点两条，
 * 不同时跑（避免 WiFi 与 BLE 在 2.4GHz 上的内部共存干扰）。 */

#include "protocol.h"
#include "event_codes.h"
#include "logbuf.h"
#include "cfg.h"
#include "transport.h"
#include "keyseq.h"
#include "usb_device.h"
#include "macro.h"
#include "ble_svc.h"
#include "wifi_sta.h"
#include "ota.h"
#include "boot_loader.h"
#include "led.h"
#include <string.h>

#ifndef KEYFERRY_HOST_TEST
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include "esp_log.h"
#include "class/hid/hid_device.h"
#include "nvs.h"
static const char *TAG = "kf_main";

/* esp_tinyusb v2 在 CFG_TUD_HID>0（CONFIG_TINYUSB_HID_COUNT=1）时要求应用提供这两个
 * 回调，库内不是 weak 符号；usb_device.c 被契约锁定不可修改，故在启动编排里给出最小
 * 空实现：本设备只用 IN report（键盘/鼠标上报），不处理主机 GET_REPORT / SET_REPORT。
 * get 返回 0 表示无数据，TinyUSB 会按 HID 规范自行响应。 */
uint16_t tud_hid_get_report_cb(uint8_t instance, uint8_t report_id,
                               hid_report_type_t report_type,
                               uint8_t *buffer, uint16_t reqlen)
{
    (void)instance; (void)report_id; (void)report_type;
    (void)buffer; (void)reqlen;
    return 0;
}

void tud_hid_set_report_cb(uint8_t instance, uint8_t report_id,
                           hid_report_type_t report_type,
                           uint8_t const *buffer, uint16_t bufsize)
{
    (void)instance;
    /* 🔴 主机通过 HID OUTPUT report 下发键盘 LED 状态（2026-12-10 修正）。
     *
     * 🔴🔴 关键陷阱：本设备用的是 TUD_HID_INOUT_DESCRIPTOR（带中断 OUT 端点），
     *     且有两条完全不同的路径，缓冲区语义相反：
     *
     *   ① 中断 OUT 端点（Windows 的 kbdhid 走这条）：
     *      hid_device.c:410 传的是 `tud_hid_set_report_cb(instance, 0, ...)`,
     *      **report_id 恒为 0**，且**不做 ID 剥离** →
     *      buffer[0] = Report ID(1)，buffer[1] = 真正的 LED 位。
     *
     *   ② 控制传输 SET_REPORT：
     *      hid_device.c:337-340 会剥掉 ID，
     *      report_id = 1，buffer[0] = 真正的 LED 位。
     *
     * 原实现无条件取 buffer[0]，于是在路径①下 s_leds 被写成 0x01：
     *   - caps_lock() = 0x01 & 0x02 = 恒 false → **CapsLock 补偿彻底失效**
     *   - num_lock()  = 0x01 & 0x01 = 恒 true
     * 这正好解释了真机日志里 `code=1000 a1=1 a2=2`：
     *   a1=1 是 Report ID、a2=2 是「ID + LED」两字节 —— 当时误判成
     *   「NumLock 开、CapsLock 关」，其实压根没读到 LED。
     *
     * LED 位定义（USB HID 规范 + TinyUSB hid.h:380-384）：
     *   bit0 = NumLock, bit1 = CapsLock, bit2 = ScrollLock */
    if (report_type == HID_REPORT_TYPE_OUTPUT && buffer) {
        if (report_id == 0 && bufsize >= 2 && buffer[0] == 1) {
            usb_device_set_led_state(buffer[1]);   /* 中断 OUT 端点：跳过 Report ID */
            /* 诊断：a1=实际 LED 位，a2=1 表示走的是中断 OUT 路径。
             * 排查 CapsLock 补偿时看这里：a1 的 bit1 就是 CapsLock。
             * 原来那条诊断记的是 buffer[0]（=Report ID=1），把「读到 ID」
             * 误当成「NumLock 开、CapsLock 关」，是本次 bug 的误判源头。 */
            logbuf_append(KF_LV_I, KF_EVT_USB_ENUMERATED, KF_LINK_FW,
                          0, 0, 0, (int32_t)buffer[1], 1);
        } else if (bufsize >= 1) {
            usb_device_set_led_state(buffer[0]);   /* 控制传输：已是 LED 位 */
            logbuf_append(KF_LV_I, KF_EVT_USB_ENUMERATED, KF_LINK_FW,
                          0, 0, 0, (int32_t)buffer[0], 2);
        }
    }
}
#endif

static uint8_t s_link = KF_LINK_BLE;

/** 切换链路：先停旧再启新，保证互斥。供 CMD 的 set link 调用。 */
void kf_switch_link(uint8_t link)
{
    if (link == s_link) { return; }
    if (s_link == KF_LINK_BLE)        { ble_svc_stop(); }
    if (s_link == KF_LINK_HOTSPOT)    { wifi_sta_stop(); }
    if (link == KF_LINK_HOTSPOT)      { wifi_sta_start(); }
    else                              { ble_svc_start(); }
    s_link = link;
    cfg_set_str(KF_CFG_LINK, link == KF_LINK_HOTSPOT ? "hotspot" : "ble");
    logbuf_append(KF_LV_I, KF_EVT_LINK_SWITCH, (uint8_t)link, 0, 0, 0, 0, 0);
}

#ifndef KEYFERRY_HOST_TEST
void app_main(void)
{
    /* 🔴 必须最先调用：新固件若处于 PENDING_VERIFY，不标记有效的话
     * bootloader 会在下次复位时自动回滚，OTA 等于白做。 */
    ota_mark_valid();

    cfg_init();

    /* 🔴 每次烧写（OTA）后默认关闭 WiFi（安全）：ota_commit 置 just_ota 标记，
     *    这里读到就关 WiFi 并清标记；需在 App 设备页手动再打开。 */
    {
        int just_ota = 0;
        nvs_handle_t h;
        if (nvs_open("keyferry", NVS_READONLY, &h) == ESP_OK) {
            uint8_t v = 0;
            if (nvs_get_u8(h, "just_ota", &v) == ESP_OK) { just_ota = v; }
            nvs_close(h);
        }
        if (just_ota) {
            cfg_set_str(KF_CFG_WIFI_EN, "0");
            if (nvs_open("keyferry", NVS_READWRITE, &h) == ESP_OK) {
                nvs_set_u8(h, "just_ota", 0);
                nvs_commit(h);
                nvs_close(h);
            }
        }
    }

    /* 🔴 必须在 cfg_init() 之后（2026-12-10 修）。
     *
     * 原实现把本调用放在 cfg_init() 之前，而它内部要 nvs_open() —— 此时 NVS
     * 还没初始化，nvs_open 返回 ESP_ERR_NVS_NOT_INITIALIZED，函数直接 return，
     * REG_WRITE(RTC_CNTL_OPTION1_REG, 0) 永远执行不到。
     *
     * 后果：远程进过下载模式后，RTC 标志一直留着，每次复位都回下载模式，
     * 看起来像变砖，只有彻底断电（RTC 域失电）才能恢复。
     * 这正是 boot_loader.c 注释里描述的「变砖」现象的真实根因。 */
    kf_bootloader_clear_pending();

    logbuf_init();
    usb_device_init();
    led_init();          /* 🔴 必须在 usb_device_init 之后：要先能读 USB 状态 */
    led_update();        /* 开机先把灯点起来，让用户知道上电了 */
    transport_init();
    keyseq_init();
    macro_init();
    ble_svc_init();

    char link[16] = "ble";
    cfg_get_str(KF_CFG_LINK, link, sizeof(link), KF_DEFAULT_LINK);
    if (strcmp(link, "hotspot") == 0) { kf_switch_link(KF_LINK_HOTSPOT); }
    else                              { ble_svc_start(); }

    /* 🔴 开机常连局域网（2026-12-09 新增，免按键烧录）。
     *
     * 背景：原来 WiFi 只在 BLE 维护命令触发时才启动，导致每次烧录都要
     * 先让设备进下载模式或先连 BLE，很麻烦且一旦 BLE 断了就彻底没法烧。
     *
     * 现在开机就用 NVS 里的凭据连局域网并保持，PC 直接 POST /api/ota。
     * BLE 继续跑：CONFIG_ESP_COEX_SW_COEXIST_ENABLE=y 已开启软件共存，
     * 两者可以同时工作（2.4G 分时，吞吐略有下降，对本项目无影响）。
     *
     * 没配过网时返回 -1，静默跳过 —— 等 App 通过 BLE 下发凭据即可。 */
    char wifi_en[8];
    cfg_get_str(KF_CFG_WIFI_EN, wifi_en, sizeof(wifi_en), "0");
    if (strcmp(wifi_en, "1") != 0) {
        ESP_LOGI(TAG, "WiFi 未启用（wifi_en=0），不启动（App 设置里可开）");
    } else {
        int wrc = wifi_sta_start_always_on();
        if (wrc == 0) {
            ESP_LOGI(TAG, "WiFi 已启用并启动");
        } else if (wrc == -1) {
            ESP_LOGI(TAG, "WiFi 已启用但未配置凭据（先用 App 配网）");
        } else {
            ESP_LOGW(TAG, "WiFi 启动失败 rc=%d", wrc);
        }
    }

    ESP_LOGI(TAG, "KeyFerry %s 就绪；当前链路 %s", KF_FW_VERSION, link);
    /* 主循环只做状态维护；USB/BLE/HTTP 各自有回调上下文 */
    while (1) {
        vTaskDelay(pdMS_TO_TICKS(1000));
        usb_device_cdc_banner_once();   /* 脚本模式（CDC）连上后自报一行，便于确认枚举 */
        ble_svc_notify_status();
    }
}
#endif
