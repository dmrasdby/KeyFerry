/* USB 复合设备：HID 键盘+鼠标在 Interface 0，MSC 在其后，带 IAD。
 *
 * 为什么没用 CDC：sdkconfig.defaults 已关 CONFIG_TINYUSB_CDC_ENABLED。
 * ESP32-S3 的 USB-OTG 与 USB-Serial-JTAG 共用同一个内部 PHY，同一时刻只能一个
 * 工作，启用 CDC 会让 console 抢占 PHY；日志与烧录一律走 UART0 桥接口。
 *
 * 键盘 report 用 TinyUSB 标准 TUD_HID_REPORT_DESC_KEYBOARD()（8 字节、无 Report ID
 * 亦可覆盖 BIOS），另保留 Keypad usage 区（历史遗留，当前无发送 numpad 键码的路径）。
 * MSC 的块读写实现在 msc_ramdisk.c（片内 SRAM RAM 盘，不是 flash 分区）。 */

#include "usb_device.h"
#include "protocol.h"
#include "event_codes.h"
#include "logbuf.h"

#ifndef KEYFERRY_HOST_TEST
/* esp_tinyusb v2.x 破坏性改名：必须用 TINYUSB_DEFAULT_CONFIG() 宏，
 * 旧的 device_descriptor / configuration_descriptor / external_phy / .descriptor.hid
 * 全部不存在（v1 废弃），照抄会直接编译失败。见官方迁移指南：
 * https://docs.espressif.com/projects/esp-usb/en/latest/device/migration-guides/v2/tinyusb.html */
#include "tinyusb.h"
#include "tinyusb_default_config.h"
#include "tusb.h"
#include "class/hid/hid_device.h"
#include "class/cdc/cdc_device.h"
#include "class/msc/msc.h"
#include "msc_ramdisk.h"
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include "nvs.h"
#include "esp_system.h"
#include "esp_log.h"

static const char *TAG = "kf_usb";
static volatile uint8_t s_state = KF_USB_DETACHED;   /* 上电默认未连接，等 ATTACHED 才变 ENUM */
static SemaphoreHandle_t s_hid_lock;

/* 键盘 report ID 1 / 鼠标 report ID 2，用 Report ID 区分键鼠。
 * Keypad usage 保留在 keyboard 描述符里（历史遗留，无实际使用）。 */
static const uint8_t s_hid_report_desc[] = {
    TUD_HID_REPORT_DESC_KEYBOARD(HID_REPORT_ID(1)),
    TUD_HID_REPORT_DESC_MOUSE(HID_REPORT_ID(2)),
};

/* HID（键盘+鼠标，Interface 0）+ CDC 串口（脚本模式 方案 S）复合设备。
 *
 * 🔴 bInterval（TUD_HID_INOUT_DESCRIPTOR 最后一个参数）保持 **1ms**（打字提速来源）。
 * 🔴 bMaxPower 如实声明 500mA（USB 2.0 单口上限），避免带电流检测的主机过流复位。
 * 🔴 端点分配：HID IN=0x81 / OUT=0x01；CDC 通知 IN=0x82 / 数据 OUT=0x02 / 数据 IN=0x83。
 *    接口数 = 3（HID 0 + CDC 控制 1 + CDC 数据 2）。console 仍走 UART0，不占 USB CDC。 */
static const uint8_t s_cfg_desc_hid_cdc[] = {
    TUD_CONFIG_DESCRIPTOR(1, 3, 0,
                          TUD_CONFIG_DESC_LEN + TUD_HID_INOUT_DESC_LEN + TUD_CDC_DESC_LEN,
                          TUSB_DESC_CONFIG_ATT_REMOTE_WAKEUP, 500),
    TUD_HID_INOUT_DESCRIPTOR(0, 0, HID_ITF_PROTOCOL_NONE,
                            sizeof(s_hid_report_desc), 0x01, 0x81, 64, 1),
    TUD_CDC_DESCRIPTOR(1, 0, 0x82, 8, 0x02, 0x83, 64),
};

/* U 模式（方案 U）：HID + MSC 只读盘（Windows 显示盘符）。默认不启用，
 * 由 CMD {"c":"usb_mode","v":"msc"|"cdc"} 运行时切换，避免禁 U 盘的主场景里始终暴露盘符。 */
static const uint8_t s_cfg_desc_hid_msc[] = {
    TUD_CONFIG_DESCRIPTOR(1, 2, 0,
                          TUD_CONFIG_DESC_LEN + TUD_HID_INOUT_DESC_LEN + TUD_MSC_DESC_LEN,
                          TUSB_DESC_CONFIG_ATT_REMOTE_WAKEUP, 500),
    TUD_HID_INOUT_DESCRIPTOR(0, 0, HID_ITF_PROTOCOL_NONE,
                            sizeof(s_hid_report_desc), 0x01, 0x81, 64, 1),
    TUD_MSC_DESCRIPTOR(1, 0, 0x02, 0x82, 64),
};

/* v2.x：HID report descriptor 由回调返回，不再是配置结构体成员 */
uint8_t const *tud_hid_descriptor_report_cb(uint8_t instance)
{
    (void)instance;
    return s_hid_report_desc;
}

/* v2.x：mount/umount 回调已被组件内部接管，重复定义会 multiple definition。
 * 状态迁移统一走 event_cb；SUSPENDED/RESUMED 由 TinyUSB 事件上报。 */
static void kf_usb_event_cb(tinyusb_event_t *event, void *arg)
{
    (void)arg;
    switch (event->id) {
    case TINYUSB_EVENT_ATTACHED:
        usb_device_set_usb_state(KF_USB_ENUM);
        logbuf_append(KF_LV_I, KF_EVT_USB_ENUMERATED, KF_LINK_FW, 0, 0, 0, 0, 0);
        break;
    case TINYUSB_EVENT_DETACHED:
        usb_device_set_usb_state(KF_USB_DETACHED);
        break;
/* SUSPENDED/RESUMED 在 tinyusb.h 里被 CONFIG_TINYUSB_SUSPEND_CALLBACK /
 * CONFIG_TINYUSB_RESUME_CALLBACK 包着，未开启时枚举值不存在，必须同样条件编译。 */
#ifdef CONFIG_TINYUSB_SUSPEND_CALLBACK
    case TINYUSB_EVENT_SUSPENDED:
        usb_device_set_usb_state(KF_USB_SUSPEND);
        break;
#endif
#ifdef CONFIG_TINYUSB_RESUME_CALLBACK
    case TINYUSB_EVENT_RESUMED:
        usb_device_set_usb_state(KF_USB_ACTIVE);
        break;
#endif
    default:
        break;
    }
}

static void usb_install_driver(const uint8_t *desc)
{
    tinyusb_config_t cfg = TINYUSB_DEFAULT_CONFIG(kf_usb_event_cb);
    cfg.port = TINYUSB_PORT_FULL_SPEED_0;              /* S3 只有 USB1.1 Full Speed */
    cfg.descriptor.full_speed_config = desc;           /* v2 字段名 */
    cfg.phy.self_powered = false;                      /* 从电脑 VBUS 取电 */
    esp_err_t e = tinyusb_driver_install(&cfg);
    if (e != ESP_OK) { ESP_LOGE(TAG, "tinyusb install 失败: %s", esp_err_to_name(e)); }
}

/* USB 配置模式存 NVS（namespace "keyferry"，key "usb_msc"）：0=HID+CDC（默认），1=HID+MSC(U盘)。
 * 🔴 切换模式用「写 NVS + 重启」，开机静态选择描述符（不做运行时 uninstall/reinstall——
 *    实测动态重装后复合设备 Code 10 无法启动；静态枚举与旧版一致、可靠）。 */
static bool kf_usb_mode_msc(void)
{
    nvs_handle_t h; uint8_t v = 0;
    if (nvs_open("keyferry", NVS_READONLY, &h) == ESP_OK) {
        if (nvs_get_u8(h, "usb_msc", &v) != ESP_OK) { v = 0; }
        nvs_close(h);
    }
    return v != 0;
}

static void kf_usb_set_mode_nvs(bool msc)
{
    nvs_handle_t h;
    if (nvs_open("keyferry", NVS_READWRITE, &h) == ESP_OK) {
        nvs_set_u8(h, "usb_msc", msc ? 1 : 0);
        nvs_commit(h);
        nvs_close(h);
    }
}

static void usb_reboot_task(void *arg)
{
    (void)arg;
    vTaskDelay(pdMS_TO_TICKS(500));   /* 让 CMD 响应/BLE 回包先发出 */
    esp_restart();
    vTaskDelete(NULL);
}

void usb_device_switch_usb(bool msc)
{
    /* 已是目标模式则不重启（App 每次选输入方式都会发 usb_mode，避免无谓重启） */
    if (kf_usb_mode_msc() == msc) { return; }
    kf_usb_set_mode_nvs(msc);
    xTaskCreate(usb_reboot_task, "kf_usbreboot", 3072, NULL, 5, NULL);
}

void usb_device_init(void)
{
    s_hid_lock = xSemaphoreCreateMutex();
    bool msc = kf_usb_mode_msc();
    usb_install_driver(msc ? s_cfg_desc_hid_msc : s_cfg_desc_hid_cdc);
    if (msc) { msc_ramdisk_init(); }   /* RAM 盘只在 U 模式分配，省内部 RAM 给 WiFi */
    ESP_LOGI(TAG, "USB 已安装：%s", msc ? "HID+MSC(U盘)" : "HID+CDC(串口)");
}

/* 等 HID IN 端点空闲再发报告（2026-12-10 修「末尾丢字」）。
 *
 * 🔴 为什么必须等：
 *   tud_hid_n_report() 内部第一步是 usbd_edpt_claim()，端点处于 BUSY 时
 *   直接返回 false，**这份报告就被静默丢弃，没有任何重试**。
 *   而返回 true 也只代表"已入队"，不代表主机收到了。
 *
 *   原来用固定延时猜主机何时轮询（按下后 8ms、松开后 15ms），
 *   但 HID 端点的 bInterval 是 10ms（见 s_cfg_desc 的 TUD_HID_INOUT_DESCRIPTOR），
 *   8ms 时端点大概率还没被轮询过、仍 BUSY → 松开报告被丢。
 *   中间字符丢了能靠下一个字符的 press 报告隐式释放兜底，
 *   只有**最后一个字符**没有后续报告兜底 → 表现为「末尾偶发少字」。
 *
 *   正确做法是用 TinyUSB 提供的 tud_hid_n_ready() 问端点状态，
 *   而不是猜时间。超时上限 50ms（5 个轮询周期），超时后仍尝试发送并计数。 */
static bool hid_wait_ready(uint32_t timeout_ms)
{
    uint32_t waited = 0;
    while (!tud_hid_n_ready(0)) {
        if (waited >= timeout_ms) { return false; }
        vTaskDelay(pdMS_TO_TICKS(1));
        waited++;
    }
    return true;
}

/* 等最后一份报告真正发出去（2026-12-10 新增）。
 *
 * 用途：键序任务收尾时调用，确保最后一个字符的报告已被主机取走，
 * 再去做 logbuf 的 flash 写 / BLE Notify —— 那些操作可能冻结 tud_task
 * 数十毫秒，期间若发生 USB 复位，已入队的报告会被清掉（末尾丢字）。
 *
 * 返回：true = 端点已空闲（报告已被取走），false = 超时。 */
/* Alt + 小键盘十进制码（整段持锁，直接发底层报告）。
 * 报告第 0 字节 0x04 = 左 Alt；数字用小键盘 usage（KP0=0x62, KP1..9=0x59..0x61）。 */
int usb_device_send_alt_code(uint32_t code, uint32_t digit_delay_ms)
{
    if (!tud_ready() || !s_hid_lock) { return -1; }
    if (xSemaphoreTake(s_hid_lock, pdMS_TO_TICKS(100)) != pdTRUE) { return -1; }

    static const uint8_t kp[10] = {
        0x62, 0x59, 0x5A, 0x5B, 0x5C, 0x5D, 0x5E, 0x5F, 0x60, 0x61
    };
    char dig[8];
    int nd = 0;
    if (code == 0) { dig[nd++] = '0'; }
    else {
        char rev[8]; int nr = 0;
        while (code > 0 && nr < 7) { rev[nr++] = (char)('0' + (int)(code % 10)); code /= 10; }
        while (nr > 0) { dig[nd++] = rev[--nr]; }
    }

    bool ok = true;
    uint8_t alt[8] = { 0x04, 0, 0, 0, 0, 0, 0, 0 };
    hid_wait_ready(50); ok = tud_hid_n_report(0, 1, alt, sizeof(alt)) && ok;
    vTaskDelay(pdMS_TO_TICKS(2));       /* 主机先看到 Alt 按下（bInterval=1ms 下 2ms 足够） */

    for (int i = 0; i < nd; ++i) {
        uint8_t d[8] = { 0x04, 0, 0, 0, 0, 0, 0, 0 };
        d[2] = kp[dig[i] - '0'];
        hid_wait_ready(50); ok = tud_hid_n_report(0, 1, d, sizeof(d)) && ok;
        vTaskDelay(pdMS_TO_TICKS(1));   /* bInterval=1ms：1 个轮询周期即可换下一个键 */
        uint8_t z[8] = { 0x04, 0, 0, 0, 0, 0, 0, 0 };   /* 松开数字，仍按着 Alt */
        hid_wait_ready(50); ok = tud_hid_n_report(0, 1, z, sizeof(z)) && ok;
        vTaskDelay(pdMS_TO_TICKS(digit_delay_ms));
    }

    uint8_t rel[8] = { 0, 0, 0, 0, 0, 0, 0, 0 };        /* 松开 Alt → 主机插入字符 */
    hid_wait_ready(50); ok = tud_hid_n_report(0, 1, rel, sizeof(rel)) && ok;
    vTaskDelay(pdMS_TO_TICKS(2));

    xSemaphoreGive(s_hid_lock);
    return ok ? 0 : -1;
}

bool usb_device_flush_hid(void)
{
    if (!tud_ready()) { return false; }
    return hid_wait_ready(100);   /* 100ms ≈ 10 个轮询周期，足够 */
}

int usb_device_send_key(uint8_t mod, uint8_t kc)
{
    if (!tud_ready() || !s_hid_lock) { return -1; }
    if (xSemaphoreTake(s_hid_lock, pdMS_TO_TICKS(50)) != pdTRUE) { return -1; }
    /* 🔴 报告数据里**不能**再带 Report ID 前缀。
     * tud_hid_n_report(0, 1, ...) 的第二个参数已经是 report_id，
     * TinyUSB 会自己把它拼到前面；这里若再放一个 1，
     * 主机会把 report[0] 当成 modifier 字节 → 整个 8 字节报告错位，
     * 表现为「固件报告按键成功、主机完全没反应」。
     * 真机 2026-12-08 踩到：键序跑完 nfail=0，但记事本一个字都没进。 */
    uint8_t report[8] = { mod, 0, kc, 0, 0, 0, 0, 0 };  /* 8 字节键盘报告 */

    /* 按下：重试直到主机端点**真正接收**这个报告（最多 ~300ms）。
     * 🔴 原实现只 try 一次 hid_wait_ready(50) 就发，端点忙时 tud_hid_n_report 返回
     *    false → 报告直接丢，表现为「随机丢字」（2026-12-12 真机：A B\nC 只出 AB，
     *    状态计数 fail=5 但 A/B/C 部分出现）。改为「发不出去就小睡再发」直到成功。 */
    bool ok = false;
    for (int t = 0; t < 60; ++t) {
        if (tud_hid_n_report(0, 1, report, sizeof(report))) { ok = true; break; }
        vTaskDelay(pdMS_TO_TICKS(5));
    }

    /* 按住时长：普通键 4ms（bInterval=1ms 下 4 个轮询周期，足够主机登记按下）；
     * 纯修饰键 60ms（切输入法要求识别为「单击 Shift」）。 */
    uint8_t hold_ms = (kc == 0 && mod != 0) ? 60 : 4;
    vTaskDelay(pdMS_TO_TICKS(hold_ms));

    /* 松开：同样重试直到排上队，否则末尾字符卡住/丢。 */
    uint8_t release[8] = { 0, 0, 0, 0, 0, 0, 0, 0 };
    for (int t = 0; t < 60; ++t) {
        if (tud_hid_n_report(0, 1, release, sizeof(release))) { break; }
        vTaskDelay(pdMS_TO_TICKS(5));
    }

    /* 松键后等 2ms（2 个轮询周期），让主机处理完再发下一次按下（避免两次报告被合并）。 */
    vTaskDelay(pdMS_TO_TICKS(2));
    xSemaphoreGive(s_hid_lock);
    return ok ? 0 : -1;
}

/* 把 int16 钳到 HID 鼠标声明的逻辑范围（描述符是 0x81..0x7F，即 -127..127）。 */
static int8_t clamp_i8(int16_t v)
{
    if (v > 127) { return 127; }
    if (v < -127) { return -127; }
    return (int8_t)v;
}

int usb_device_send_mouse(int16_t x, int16_t y, uint8_t buttons)
{
    if (!tud_ready()) { return -1; }
    /* 🔴 改用 TinyUSB 官方 API 并发满 5 字节（2026-12-10 修）。
     *
     * 原来手拼 4 字节 { buttons, x, y, 0 }，但 TUD_HID_REPORT_DESC_MOUSE
     * 声明的是 buttons(1) + X(1) + Y(1) + wheel(1) + pan(1) = **5 字节**。
     * HID 报告是定长（HID 1.11 §6.2.2），短报告属畸形 —— Windows 通常补零
     * 容忍，但不同主机行为不一，且会掩盖真实问题。
     *
     * tud_hid_n_mouse_report() 内部按 hid_mouse_report_t 发 5 字节，是正确的。
     * 同时把 x/y 钳位：原来 (uint8_t)x 直接截断，x=300 变 44、x=-200 变 56
     * （反向跳动）。 */
    if (!tud_hid_n_ready(0)) { return -1; }
    return tud_hid_n_mouse_report(0, 2, buttons, clamp_i8(x), clamp_i8(y), 0, 0)
           ? 0 : -1;
}

bool usb_device_is_mounted(void) { return tud_mounted(); }

void usb_device_set_usb_state(uint8_t state)
{
    if (s_state == state) { return; }
    s_state = state;
    uint16_t evt = (state == KF_USB_ACTIVE) ? KF_EVT_USB_SOF_ACTIVE
                 : (state == KF_USB_SUSPEND) ? KF_EVT_USB_SUSPEND
                 : (state == KF_USB_DETACHED) ? KF_EVT_USB_REMOVED
                 : KF_EVT_USB_ENUMERATED;
    logbuf_append(KF_LV_I, evt, KF_LINK_FW, 0, 0, 0, 0, 0);
}

uint8_t usb_device_get_usb_state(void) { return s_state; }

/* ---- CDC 串口写（脚本模式 方案 S）---- */
bool usb_device_cdc_connected(void) { return tud_cdc_connected(); }

void usb_device_cdc_write(const void *data, uint32_t len)
{
    if (!tud_cdc_connected() || data == NULL || len == 0) { return; }
    const uint8_t *p = (const uint8_t *)data;
    uint32_t off = 0;
    while (off < len && tud_cdc_connected()) {
        size_t w = tud_cdc_write(p + off, len - off);
        tud_cdc_write_flush();
        off += (uint32_t)w;
        if (w == 0) { vTaskDelay(pdMS_TO_TICKS(1)); }
    }
    tud_cdc_write_flush();
}

static bool s_cdc_banner_sent = false;
void usb_device_cdc_banner_once(void)
{
    if (s_cdc_banner_sent) { return; }
    if (tud_cdc_connected()) {
        usb_device_cdc_write("KF_CDC_READY\n", 13);
        s_cdc_banner_sent = true;
    }
}

/* v2.x 已删除 tud_mount_cb / tud_umount_cb（组件内部接管，重复定义会链接冲突）。
 * suspend/resume 由上方的 event_cb 处理；SOF 状态在 tud_sof_cb 里置 active，
 * 只在状态真正变化时记日志（usb_device_set_usb_state 内部已去重）。 */

/* SOF 每 1ms 一次，收到即「主机在轮询」 */
void tud_sof_cb(uint32_t frame_count)
{
    (void)frame_count;
    usb_device_set_usb_state(KF_USB_ACTIVE);
}

/* ---- 键盘 LED 状态（2026-12-09 新增）----
 *
 * 主机通过 HID OUTPUT report 下发 LED 状态，TinyUSB 会调
 * tud_hid_set_report_cb。固件在这里记录，供键序引擎补偿大小写。
 *
 * 🔴 为什么必须补偿：发「Shift+字母」得到大写还是小写，取决于主机
 *    CapsLock 状态。用户开着 CapsLock 时，我们发 Shift+字母会得到小写、
 *    发裸字母会得到大写 —— 大小写整个反掉。
 *
 * 开机时主机还没下发过 LED 状态，默认按关闭处理（绝大多数场景）。 */
static uint8_t s_leds;

/* 🔴 位定义按 USB HID 规范（Keyboard Output Report）：
 *   bit0 = NumLock, bit1 = CapsLock, bit2 = ScrollLock,
 *   bit3 = Compose, bit4 = Kana
 * 不要和某些教程里「bit0=Caps」的写法混淆 —— 那个是错的。 */
void usb_device_set_led_state(uint8_t leds) { s_leds = leds; }
bool usb_device_caps_lock(void) { return (s_leds & 0x02u) != 0; }   /* bit1 */
bool usb_device_num_lock(void)  { return (s_leds & 0x01u) != 0; }   /* bit0 */
#else  /* KEYFERRY_HOST_TEST */
void usb_device_init(void) {}
int usb_device_send_key(uint8_t mod, uint8_t kc) { (void)mod; (void)kc; return 0; }
int usb_device_send_mouse(int16_t x, int16_t y, uint8_t b) { (void)x;(void)y;(void)b; return 0; }
bool usb_device_is_mounted(void) { return true; }
bool usb_device_cdc_connected(void) { return false; }
void usb_device_cdc_write(const void *d, uint32_t n) { (void)d; (void)n; }
void usb_device_cdc_banner_once(void) {}
static uint8_t s_state = KF_USB_DETACHED;
void usb_device_set_usb_state(uint8_t s) { s_state = s; }
uint8_t usb_device_get_usb_state(void) { return s_state; }
/* host 单测：LED 状态可控，方便验证大小写补偿逻辑 */
static uint8_t s_leds;
void usb_device_set_led_state(uint8_t leds) { s_leds = leds; }
bool usb_device_caps_lock(void) { return (s_leds & 0x02u) != 0; }   /* bit1 */
bool usb_device_num_lock(void)  { return (s_leds & 0x01u) != 0; }   /* bit0 */
bool usb_device_flush_hid(void) { return true; }                    /* 无真实端点 */
int  usb_device_send_alt_code(uint32_t c, uint32_t d) { (void)c; (void)d; return 0; }
#endif
