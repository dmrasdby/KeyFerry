#ifndef KF_BLE_SVC_H
#define KF_BLE_SVC_H

#include <stddef.h>
#include <stdint.h>
#include <stdbool.h>

/* NimBLE GATT server。UUID 与特征逐字取自协议规范 §2。
 * 链路单选互斥：切热点时由 app_main 调 ble_svc_stop()。 */

void ble_svc_init(void);
void ble_svc_start(void);
void ble_svc_stop(void);
void ble_svc_notify_status(void);
int  ble_svc_notify_log_chunk(const char *data, size_t n);
bool ble_svc_is_connected(void);

/* 链路切换：实现在 app_main.c，供 CMD 的 `set link` 分派调用。
 * link 取 kf_link_t 中的 KF_LINK_BLE / KF_LINK_HOTSPOT。 */
void kf_switch_link(uint8_t link);

#endif
