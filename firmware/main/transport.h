#ifndef KF_TRANSPORT_H
#define KF_TRANSPORT_H

#include <stdint.h>
#include <stdbool.h>
#include <stddef.h>
#include "protocol.h"

/* 统一入口：BLE TEXT 特征与 HTTP POST /api/text 都汇入 text_input(frame)，
 * 之后的处理链路完全一样（开发文档 §9.1：链路只是入口不同）。
 *
 * 契约 §1 六步严格按顺序校验，任一步失败都记对应事件码并拒绝，不进入 READY：
 *   1 len <= max_len(4096)  2 len == 实际载荷长度  3 seq > last_seq
 *   4 模式 A 校 UTF-8 / 模式 B 校可打印 ASCII  5 写 RAM 盘 KF.txt 成功  6 才置 READY(seq)
 * 事件码映射：3000 收帧 → 3001 超长(10) / 9000 长度不符(12) / 3002 序号(11) /
 *   9000 编码(13) / 3005 写盘失败(30) → 3003 写盘成功 → 3004 进入 READY。
 * 取舍：契约 §6 未给"长度不符/编码失败"专码，这两步记 9000 通用错误并在 a1 带 §7 错误码，
 * 不擅自新增契约里没有的事件码。 */

typedef struct {
    uint32_t max_len;
    uint32_t last_seq;
    uint32_t ready_seq;   /* 0 表示尚无内容（契约 §3） */
    bool     ready;
} kf_rx_state_t;

/* 日志回调签名只含契约 §6 白名单字段，绝不出现 text/content/payload/title/wifi_pass/token。
 * 纯逻辑不依赖任何日志实现，host 单测用假回调即可捕获每一步的事件码。 */
typedef void     (*kf_log_fn)(void *ctx, uint8_t lv, uint16_t code, uint8_t link,
                              uint32_t seq, uint32_t len, uint32_t ms,
                              int32_t a1, int32_t a2);
/* 写盘回调：收到的是已拼好的 KF.txt 字节流（UTF-8 BOM + CRLF），返回 0 成功 */
typedef int      (*kf_write_fn)(void *ctx, const uint8_t *data, size_t n);
/* 单调毫秒钟，供日志 ms 字段；host 单测可注入假时钟 */
typedef uint32_t (*kf_now_ms_fn)(void *ctx);

typedef struct {
    kf_write_fn   write;
    kf_log_fn     log;
    kf_now_ms_fn  now_ms;
    void         *ctx;
    uint8_t       link;      /* kf_link_t：入口链路，写日志用 */
    uint8_t      *scratch;   /* 拼装 KF.txt 的缓冲区，由调用方提供，避免纯逻辑内分配 */
    size_t        scratch_size;
} kf_transport_io_t;

typedef struct {
    uint8_t     err;      /* §7 错误码 */
    uint16_t    evt;      /* 最终事件码 */
    uint32_t    seq;
    uint32_t    len;
    bool        ready;    /* 是否置 READY */
    kf_frame_t  frame;
} kf_transport_result_t;

/* 纯函数：构造 KF.txt 内容（BOM + 载荷 + 换行规范化为 CRLF），返回字节数；容量不足返回 0 */
size_t kf_build_kf_txt(const uint8_t *payload, size_t len,
                       uint8_t *out, size_t outcap);
bool   kf_is_valid_utf8(const uint8_t *s, size_t n);
bool   kf_is_printable_ascii(const uint8_t *s, size_t n);

/* 六步全流程（纯函数，所有 I/O 经 io 注入，host 单测可完整覆盖六步） */
int kf_transport_process(const uint8_t *buf, size_t total,
                         kf_rx_state_t *state,
                         const kf_transport_io_t *io,
                         kf_transport_result_t *out);

#ifndef KEYFERRY_HOST_TEST
void           transport_init(void);
int            text_input(const uint8_t *frame, size_t total, uint8_t link); /* 返回 §7 错误码 */
bool           transport_is_ready(void);
uint32_t       transport_ready_seq(void);
const uint8_t *transport_ready_payload(size_t *len);  /* 模式 B 逐键发用；只存 RAM，绝不写日志 */
void           transport_consume_ready(uint32_t expect_seq);  /* 键序完成后回 IDLE；
                                  * 🔴 只有 ready_seq 仍等于 expect_seq 时才清除，
                                  * 防止吞掉执行期间新到的帧 */
#endif

#endif /* KF_TRANSPORT_H */
