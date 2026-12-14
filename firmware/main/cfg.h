#ifndef KF_CFG_H
#define KF_CFG_H

#include <stdint.h>
#include <stdbool.h>
#include <stddef.h>

/* NVS 设置封装。键名与默认值全部取自 protocol.h 的 KF_CFG_* / KF_DEFAULT_*，
 * 与 App 侧 Settings.kt 同名。改键名前先改 docs/协议规范.md §4。 */

void     cfg_init(void);
uint32_t cfg_get_u32(const char *key, uint32_t def);
int      cfg_get_str(const char *key, char *out, size_t cap, const char *def);
int      cfg_set_u32(const char *key, uint32_t v);
int      cfg_set_bool(const char *key, bool v);
int      cfg_set_str(const char *key, const char *v);

#endif /* KF_CFG_H */
