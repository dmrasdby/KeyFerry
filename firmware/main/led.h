/* 状态灯（WS2812B @ GPIO48）—— 契约 §4 的 `led` 配置项的真正实现。
 *
 * 2026-12-10 新增：此前 `led` 只是个能写进 NVS 但没人读的死配置。
 * 详见 led.c 文件头的完整说明。
 */
#ifndef KF_LED_H
#define KF_LED_H

#include <stdint.h>

/* 初始化 RMT 通道。失败只记警告，不影响摆渡主功能。
 * 在 app_main 里 usb_device_init() 之后、BLE 启动之前调用。 */
void led_init(void);

/* 按当前状态刷新颜色。亮度取自 cfg 的 `led`（0 = 熄灭）。
 *
 * 调用时机（不要求实时，这颗灯是「瞄一眼」用的）：
 *   - USB 枚举状态变化
 *   - BLE 连上 / 断开
 *   - 键序开始 / 结束
 *   - 用户改了 led 亮度
 * 内部自行读取各模块状态，调用方不需要传参。 */
void led_update(void);

#endif /* KF_LED_H */
