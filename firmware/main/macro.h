#ifndef KF_MACRO_H
#define KF_MACRO_H

#include <stdint.h>
#include <stddef.h>

/* 常用文本：32 条 × 512B，裸读写 macro 分区（不挂文件系统），掉电保留。
 * 🔴 日志只记 id 与长度，绝不记 title / 正文。 */

void    macro_init(void);
int     macro_put(uint8_t id, const char *title, const uint8_t *bytes, size_t n);
int     macro_del(uint8_t id);
int     macro_clear(void);
#endif
