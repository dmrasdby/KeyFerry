#ifndef KF_OTA_H
#define KF_OTA_H

#include <stdint.h>
#include <stddef.h>
#include <stdbool.h>

/* OTA：双分区写入 + 提交 + 回滚。事件码 7000~7003。
 *
 * 🔴 用法约定（2026-12-10 修订）：
 *   - ota_begin() 返回 0 成功、-1 失败（含「另一路正在刷写」）。
 *     失败后**不要**再调 ota_write()。
 *   - 任何失败路径都要调 ota_abort() 释放句柄与互斥锁，
 *     否则 ota_ops_entry_t 泄漏、分区留在半写状态、且下次 OTA 永远报忙。
 *   - 成功路径 ota_commit() 内部已释放锁，不要再调 ota_abort()。 */
int  ota_begin(uint32_t size);
int  ota_write(const uint8_t *data, size_t n);
int  ota_commit(void);
void ota_abort(void);
int  ota_rollback(void);

/* 🔴 新固件启动后必须调用一次（app_main 最前面）。
 * 不调用的话，esp_ota_set_boot_partition 留下的 PENDING_VERIFY 状态会让
 * bootloader 在下次复位时自动回滚到旧分区 —— 表现为「OTA 报成功但跑的还是旧固件」。
 * 真机 2026-12-08 踩过。
 * ⚠️ 该机制依赖 CONFIG_BOOTLOADER_APP_ROLLBACK_ENABLE=y，未开时本函数是死代码。
 * 返回：true = 本次启动是新固件首启（刚 OTA 完）；false = 正常运行。 */
bool ota_mark_valid(void);

#endif
