#ifndef KF_LOGBUF_H
#define KF_LOGBUF_H

#include <stdint.h>
#include <stdbool.h>
#include <stddef.h>
#include "protocol.h"

/* 日志 schema 逐字取自契约 §6：字段白名单只有 9 个键
 *   ts, lv, code, link, seq, len, ms, a1, a2
 * 红线（契约 §0.1 / §6 静态检查规则）：日志永不记录正文，且不提供正文开关；
 * 构造日志的函数签名里不得出现 text/content/payload/title/wifi_pass/token。
 * 因此本文件所有结构与函数参数只含数值字段与枚举，不存在任何正文/凭据缓冲区 ——
 * 见 logbuf.c 中的静态断言。
 *
 * 实现只有一层：PSRAM 32KB 环缓冲，掉电即失。
 * 🔴 早期版本有「esp_partition_* 裸读写 256KB logs 分区环形落盘（掉电保留）」，
 *    2026-12-10 已整体删除（理由见 logbuf.c 里那段注释）。
 *    logs 分区仍在分区表里占 256KB 但完全未使用 —— 任何人按旧文档排查
 *    「为什么掉电后日志丢了」都会白花时间，所以这里必须写清楚。
 * 纯逻辑（环形推进、JSONL 格式化）平台无关，test/host 单测编译的是同一份代码。 */

/* 单条日志：只有白名单 9 个字段 */
typedef struct {
    uint32_t ts;      /* 单调毫秒，相对时间避免未校时 */
    uint16_t code;    /* 事件码 */
    uint32_t seq;     /* 内容序号，无关事件填 0 */
    uint32_t len;     /* 载荷字节数（只是长度，不是内容） */
    uint32_t ms;      /* 本步耗时 */
    int32_t  a1;      /* 数字参数 */
    int32_t  a2;      /* 数字参数 */
    uint8_t  lv;      /* kf_log_level_t */
    uint8_t  link;    /* kf_link_t */
} kf_log_record_t;

/* 环形缓冲裸结构：缓冲区由调用方提供（固件用 PSRAM，host 单测用静态数组），不内嵌分配 */
typedef struct {
    uint8_t *buf;
    size_t   cap;
    size_t   head;     /* 下一个写入位置 */
    size_t   count;    /* 当前有效字节数 */
    size_t   dropped;  /* 累计被覆盖的字节数，用于导出时判断是否有缺口 */
} kf_ring_t;

void   kf_ring_init(kf_ring_t *r, uint8_t *buf, size_t cap);
void   kf_ring_push(kf_ring_t *r, const uint8_t *data, size_t n);
size_t kf_ring_snapshot(const kf_ring_t *r, uint8_t *out, size_t outsz); /* outsz 不足返回 0，不静默截断 */
size_t kf_ring_next(size_t pos, size_t step, size_t cap);

/* 格式化一行 JSONL（含结尾 \n），字段严格只有白名单；成功返回字符数，失败返回 0 */
size_t kf_log_format_jsonl(const kf_log_record_t *rec, char *out, size_t outsz);
const char *kf_link_to_str(uint8_t link);
const char *kf_level_to_str(uint8_t lv);

#ifndef KEYFERRY_HOST_TEST
/* IDF 侧接口。签名只含白名单字段，绝不接收正文/凭据。 */
void   logbuf_init(void);
void   logbuf_append(uint8_t lv, uint16_t code, uint8_t link,
                     uint32_t seq, uint32_t len, uint32_t ms,
                     int32_t a1, int32_t a2);
size_t logbuf_export_since(uint32_t since_ts, char *out, size_t outsz);
size_t logbuf_ble_chunk(const char *jsonl, size_t total, size_t offset,
                        char *out, size_t outsz);
#endif

#endif /* KF_LOGBUF_H */
