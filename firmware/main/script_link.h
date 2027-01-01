#ifndef KF_SCRIPT_LINK_H
#define KF_SCRIPT_LINK_H

#include <stdint.h>
#include <stdbool.h>
#include <stddef.h>

/* 脚本模式（方案 S：USB CDC 串口）执行器。
 *
 * 语义（2026-12-13 用户定：按内容自动拆分）：
 *   把 READY 的 UTF-8 载荷按 `{特殊键}` 令牌切成多段，按顺序执行：
 *     · 文本段 → 通过 CDC 发给 PC 脚本（KF_TXT 帧），PC 写剪贴板 + Ctrl+V；等 KF_ACK
 *     · 特殊键段 → 设备自己用 HID 发组合键（usb_device_send_key）
 *   这样「文本归粘贴、特殊键归真按键」，且顺序用 ACK 对齐，所有输入模式下特殊键都能用。
 *
 * 返回：0 = 已启动任务；-1 = 当前无 READY 载荷或任务创建失败。 */
int script_run(void);

#endif
