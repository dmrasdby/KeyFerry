#ifndef KF_USB_DEVICE_H
#define KF_USB_DEVICE_H

#include <stdint.h>
#include <stdbool.h>

/* 纯 HID 键盘+鼠标（Interface 0，带 Report ID），无 MSC/U 盘。
 * 只使用 Windows 内置类驱动，不需要 Boot Protocol 也能免驱。 */

#define KF_USB_ENUM   0
#define KF_USB_ACTIVE 1
#define KF_USB_SUSPEND 2
#define KF_USB_DETACHED 3   /* USB 未连接：没插 / 只供电 / 插错口没枚举 */

void   usb_device_init(void);
int    usb_device_send_key(uint8_t mod, uint8_t kc);
int    usb_device_send_mouse(int16_t x, int16_t y, uint8_t buttons);
bool   usb_device_is_mounted(void);
void   usb_device_set_usb_state(uint8_t state);
uint8_t usb_device_get_usb_state(void);

/* ---- 键盘 LED 状态（CapsLock / NumLock / ScrollLock）----
 *
 * 🔴 为什么需要：HID 键盘发「Shift + 字母」得到的大写/小写取决于主机的
 *    CapsLock 状态。若用户开着 CapsLock，我们发 Shift+字母会得到小写，
 *    发裸字母会得到大写 —— 大小写整个反掉（2026-12-09 真机确认）。
 *
 *    主机通过 HID 的 OUTPUT report 告知 LED 状态，TinyUSB 走
 *    tud_hid_set_report_cb 回调。固件据此补偿：CapsLock 开时把待发字符
 *    的大小写翻转后再映射，最终输出就与原文一致。
 *
 *    开机时主机尚未下发 LED 状态，默认按「关闭」处理（多数场景）。 */
void   usb_device_set_led_state(uint8_t leds);   /* bit0=Num, bit1=Caps, bit2=Scroll */
bool   usb_device_caps_lock(void);
bool   usb_device_num_lock(void);

/* 发一个「Alt + 小键盘十进制码」（Alt 码）。
 * 🔴 为什么整段做在 usb_device 里、而不是让 keyseq 分段调用：
 *    Alt 必须**按住不放**跨过所有数字键，而且要独占 HID 锁。
 *    若像以前那样 alt_down() 拿锁、再 send_key() 逐位发 —— send_key 会再抢同一把锁，
 *    抢不到就整串数字一个都发不出去（2026-12-12 真机：中文一个字都出不来）。
 *    所以这里一次性持锁、直接发底层 HID 报告，调用方只调这一个函数。
 * 返回 0 成功。-1 端点/锁异常。 */
int    usb_device_send_alt_code(uint32_t code, uint32_t digit_delay_ms);

/* 等 HID IN 端点空闲（最后一份报告已被主机取走）。
 * 键序任务收尾时调用，防止随后的 flash 写 / BLE Notify 冻结 tud_task
 * 导致末尾报告丢失。返回 true = 已空闲，false = 超时。 */
bool   usb_device_flush_hid(void);

/* ---- CDC 串口（脚本模式 方案 S）---- */
bool   usb_device_cdc_connected(void);
void   usb_device_cdc_write(const void *data, uint32_t len);
void   usb_device_cdc_banner_once(void);   /* 连上后写一行 KF_CDC_READY（仅一次，自检用） */

/* 运行时切换 USB 配置：true = HID+MSC（U盘模式，显示盘符）；false = HID+CDC（默认）。 */
void   usb_device_switch_usb(bool msc);

#endif
