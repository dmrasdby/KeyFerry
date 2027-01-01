/* 统一入口：BLE TEXT 与 HTTP POST /api/text 都汇入这里，后续链路完全相同。
 *
 * 契约 §1 六步严格按序校验；任一步失败记事件码并拒绝，绝不进入 READY，
 * 否则会出现「按下搬运键却打开上一次的旧内容」这个唯一的内容错配故障。
 *
 * 纯逻辑部分（帧解析 / 编码校验 / BOM+CRLF 拼装 / 六步流程）平台无关，
 * 通过 KEYFERRY_HOST_TEST 宏隔离 ESP-IDF 依赖，host 单测编译的是同一份代码。
 * 所有 I/O 经 kf_transport_io_t 注入：日志回调签名只含契约 §6 白名单字段。 */

#include "transport.h"
#include "protocol.h"
#include "event_codes.h"
#include "logbuf.h"

#include <string.h>

#ifndef KEYFERRY_HOST_TEST
#include "cfg.h"
#include "ble_svc.h"
#include "esp_timer.h"
#include "msc_ramdisk.h"
#endif

/* ---------------- 平台无关的纯逻辑 ---------------- */

static uint16_t rd_u16_le(const uint8_t *p)
{
    return (uint16_t)p[0] | ((uint16_t)p[1] << 8);
}

static uint32_t rd_u32_le(const uint8_t *p)
{
    return (uint32_t)p[0] | ((uint32_t)p[1] << 8) |
           ((uint32_t)p[2] << 16) | ((uint32_t)p[3] << 24);
}

bool kf_is_valid_utf8(const uint8_t *s, size_t n)
{
    size_t i = 0;
    while (i < n) {
        uint8_t c = s[i];
        size_t need;
        uint32_t cp;
        if (c < 0x80) { i++; continue; }
        else if ((c & 0xE0) == 0xC0) { need = 1; cp = c & 0x1F; }
        else if ((c & 0xF0) == 0xE0) { need = 2; cp = c & 0x0F; }
        else if ((c & 0xF8) == 0xF0) { need = 3; cp = c & 0x07; }
        else { return false; }  /* 续字节或 5/6 字节序列 */

        if (i + need >= n) { return false; }
        for (size_t k = 1; k <= need; k++) {
            if ((s[i + k] & 0xC0) != 0x80) { return false; }
            cp = (cp << 6) | (s[i + k] & 0x3F);
        }
        /* 拒绝过长编码、代理区与超出 U+10FFFF，避免把非法字节写进 KF.txt */
        if ((need == 1 && cp < 0x80) || (need == 2 && cp < 0x800) ||
            (need == 3 && cp < 0x10000) ||
            (cp >= 0xD800 && cp <= 0xDFFF) || cp > 0x10FFFF) {
            return false;
        }
        i += need + 1;
    }
    return true;
}

bool kf_is_printable_ascii(const uint8_t *s, size_t n)
{
    for (size_t i = 0; i < n; i++) {
        uint8_t c = s[i];
        /* 模式 B 的 vuc 键序只允许可见 ASCII 与空白控制字符 */
        if (!((c >= 0x20 && c <= 0x7E) || c == '\r' || c == '\n' || c == '\t')) {
            return false;
        }
    }
    return true;
}

size_t kf_build_kf_txt(const uint8_t *payload, size_t len,
                       uint8_t *out, size_t outcap)
{
    /* UTF-8 带 BOM（2026-12-10 恢复）。
     *
     * 中间试过去掉 BOM 配合 `type|clip`，但那条路在真实运行框下会把
     * UTF-8 当 GBK 解码（详见 protocol.h 里 KF_PROFILE_CMD_P1 的实测表）。
     * 现在档位命令改用 `[IO.File]::ReadAllText`，它走 .NET，
     * **带不带 BOM 都能正确识别 UTF-8 并自动剥离**（实测两种都输出
     * 纯净的「中文ABC」，无 U+FEFF 残留）。
     *
     * 所以恢复 BOM 的收益是：人工用记事本打开 KF.txt 时不会乱码。
     * 命令链路零影响。 */
    static const uint8_t bom[3] = { KF_UTF8_BOM_0, KF_UTF8_BOM_1, KF_UTF8_BOM_2 };
    if (!out || !payload || outcap < 3) {
        return 0;
    }
    size_t pos = 0;
    out[pos++] = bom[0]; out[pos++] = bom[1]; out[pos++] = bom[2];

    for (size_t i = 0; i < len; i++) {
        uint8_t c = payload[i];
        if (c == '\n') {
            /* 统一 CRLF：单独 LF 前补 CR，已有 CR 则不重复 */
            if (i == 0 || payload[i - 1] != '\r') {
                if (pos + 2 > outcap) { return 0; }
                out[pos++] = '\r';
            }
            if (pos + 1 > outcap) { return 0; }
            out[pos++] = '\n';
        } else {
            if (pos + 1 > outcap) { return 0; }
            out[pos++] = c;
        }
    }
    return pos;
}

/* 六步全流程：返回 §7 错误码（0 表示成功并已置 READY）。
 * 事件码 3000 收帧 → 各失败分支 → 3003 写盘成功 → 3004 进入 READY。
 * 契约 §6 没给「长度不符 / 编码失败」专码，这两步记 9000 通用错误并在 a1 带 §7 错误码。 */
int kf_transport_process(const uint8_t *buf, size_t total,
                         kf_rx_state_t *state,
                         const kf_transport_io_t *io,
                         kf_transport_result_t *out)
{
    if (!buf || !state || !io || !out || !io->log || !io->write ||
        !io->scratch || !io->now_ms) {
        return KF_ERR_UNKNOWN;
    }
    memset(out, 0, sizeof(*out));
    out->frame.payload = buf + (total >= KF_FRAME_HEADER_SIZE ? KF_FRAME_OFF_PAYLOAD : 0);

    uint32_t t0 = io->now_ms(io->ctx);
    io->log(io->ctx, KF_LV_I, KF_EVT_FRAME_RECEIVED, io->link,
            0, (uint32_t)total, 0, 0, 0);

    if (total < KF_FRAME_HEADER_SIZE) {
        out->err = KF_ERR_LEN_MISMATCH;
        out->evt = KF_EVT_GENERIC_ERROR;
        io->log(io->ctx, KF_LV_E, KF_EVT_GENERIC_ERROR, io->link,
                0, (uint32_t)total, io->now_ms(io->ctx) - t0, KF_ERR_LEN_MISMATCH, 0);
        return out->err;
    }

    uint32_t seq = rd_u32_le(buf + KF_FRAME_OFF_SEQ);
    uint16_t len = rd_u16_le(buf + KF_FRAME_OFF_LEN);
    uint8_t  mode = buf[KF_FRAME_OFF_MODE];
    out->seq = seq;
    out->len = len;
    out->frame.seq = seq;
    out->frame.len = len;
    out->frame.mode = mode;

    /* 第 1 步：长度上限 */
    if ((uint32_t)len > state->max_len) {
        out->err = KF_ERR_TOO_LONG;
        out->evt = KF_EVT_REJECT_TOO_LONG;
        io->log(io->ctx, KF_LV_W, KF_EVT_REJECT_TOO_LONG, io->link,
                seq, len, io->now_ms(io->ctx) - t0, KF_ERR_TOO_LONG, 0);
        return out->err;
    }

    /* 第 2 步：载荷长度与帧头一致 */
    if ((size_t)len != total - KF_FRAME_HEADER_SIZE) {
        out->err = KF_ERR_LEN_MISMATCH;
        out->evt = KF_EVT_GENERIC_ERROR;
        io->log(io->ctx, KF_LV_E, KF_EVT_GENERIC_ERROR, io->link,
                seq, len, io->now_ms(io->ctx) - t0, KF_ERR_LEN_MISMATCH, 0);
        return out->err;
    }
    out->frame.payload = buf + KF_FRAME_OFF_PAYLOAD;

    /* 第 3 步：序号严格递增 */
    if (seq <= state->last_seq) {
        out->err = KF_ERR_SEQ_NOT_INC;
        out->evt = KF_EVT_REJECT_SEQ;
        io->log(io->ctx, KF_LV_W, KF_EVT_REJECT_SEQ, io->link,
                seq, len, io->now_ms(io->ctx) - t0, KF_ERR_SEQ_NOT_INC, 0);
        return out->err;
    }

    /* 第 4 步：模式相关编码校验 */
    const uint8_t *payload = buf + KF_FRAME_OFF_PAYLOAD;
    bool enc_ok;
    if (mode == KF_MODE_A) {
        enc_ok = kf_is_valid_utf8(payload, len);
    } else if (mode == KF_MODE_B) {
        /* 模式 B 的 vuc 编码在 App 侧完成，固件只认纯 ASCII，不做中文处理 */
        enc_ok = kf_is_printable_ascii(payload, len);
    } else {
        enc_ok = false;
    }
    if (!enc_ok) {
        out->err = KF_ERR_ENCODING;
        out->evt = KF_EVT_GENERIC_ERROR;
        io->log(io->ctx, KF_LV_E, KF_EVT_GENERIC_ERROR, io->link,
                seq, len, io->now_ms(io->ctx) - t0, KF_ERR_ENCODING, mode);
        return out->err;
    }

    /* 第 5 步：写 RAM 盘 KF.txt（BOM + CRLF） */
    size_t n = kf_build_kf_txt(payload, len, io->scratch, io->scratch_size);
    if (n == 0 || io->write(io->ctx, io->scratch, n) != 0) {
        out->err = KF_ERR_DISK_WRITE;
        out->evt = KF_EVT_DISK_WRITE_FAIL;
        io->log(io->ctx, KF_LV_E, KF_EVT_DISK_WRITE_FAIL, io->link,
                seq, len, io->now_ms(io->ctx) - t0, KF_ERR_DISK_WRITE, 0);
        return out->err;
    }
    io->log(io->ctx, KF_LV_I, KF_EVT_DISK_WRITE_OK, io->link,
            seq, (uint32_t)n, io->now_ms(io->ctx) - t0, 0, 0);

    /* 第 6 步：全部通过才置 READY */
    state->last_seq = seq;
    state->ready_seq = seq;
    state->ready = true;
    out->ready = true;
    out->evt = KF_EVT_ENTER_READY;
    io->log(io->ctx, KF_LV_I, KF_EVT_ENTER_READY, io->link,
            seq, len, io->now_ms(io->ctx) - t0, 0, mode);
    return KF_ERR_NONE;
}

/* ---------------- ESP-IDF 侧粘合层 ---------------- */

#ifndef KEYFERRY_HOST_TEST

/* BOM 3 字节 + 每个 LF 最多补一个 CR：最坏 3 + 2*max_len，再加余量。
 * 之前按 max_len+16 分配，接近上限且含换行的内容会静默写盘失败（2026-12-08 审查）。 */
#define KF_SCRATCH_CAP (3u + 2u * KF_CONTENT_MAX_LEN_DEFAULT + 16u)

static kf_rx_state_t s_rx;
static uint8_t       s_scratch[KF_SCRATCH_CAP];
/* 模式 B 逐键发送要复用 READY 的载荷；只存 RAM，绝不写日志、绝不落 flash */
static uint8_t       s_ready_payload[KF_CONTENT_MAX_LEN_DEFAULT];
static size_t        s_ready_payload_len;

static void kf_log_cb(void *ctx, uint8_t lv, uint16_t code, uint8_t link,
                      uint32_t seq, uint32_t len, uint32_t ms,
                      int32_t a1, int32_t a2)
{
    (void)ctx;
    logbuf_append(lv, code, link, seq, len, ms, a1, a2);
}

static int kf_write_cb(void *ctx, const uint8_t *data, size_t n)
{
    /* 写 KF.txt（U 模式给主机读）；无 U 盘时也无害（只更新 RAM 盘镜像）。
     * 返回 0 让传输层「六步」的第 5 步照常通过。 */
    (void)ctx;
    return msc_ramdisk_write_kf_txt(data, n);
}

static uint32_t kf_now_cb(void *ctx)
{
    (void)ctx;
    return (uint32_t)(esp_timer_get_time() / 1000);
}

void transport_init(void)
{
    memset(&s_rx, 0, sizeof(s_rx));
    s_rx.max_len = cfg_get_u32(KF_CFG_MAX_LEN, KF_CONTENT_MAX_LEN_DEFAULT);
    if (s_rx.max_len > KF_CONTENT_MAX_LEN_DEFAULT) {
        /* 缓冲区按硬上限分配，配置值再大也要夹住，避免越界 */
        s_rx.max_len = KF_CONTENT_MAX_LEN_DEFAULT;
    }
    s_ready_payload_len = 0;
}

/* ---- 分片传输（2026-12-10 新增）----
 *
 * 🔴 为什么需要：BLE 单次 ATT 写入上限 = MTU - 3。协商到 MTU 517 时
 *    一次最多写 514 字节，减去 7 字节帧头 = **507 字节正文**。
 *    实测确认：payload=507（帧长 514）接受，payload=508（帧长 515）
 *    立刻回 GATT 错误 0x0D Invalid Attribute Value Length。
 *    而契约内容上限是 4096 字节 —— BLE 链路上根本送不进来。
 *
 * 协议扩展（向后兼容）：帧头 mode 字节的 **bit7** 作分片标志。
 *   - bit7 = 1：本帧是分片，后面还有。len 字段填**整段内容的总长度**。
 *   - bit7 = 0：本帧是最后一片（或唯一一片）。len 仍是总长度。
 *   老固件/老 App 只用 bit7=0 的单帧路径，完全不受影响。
 *
 * 设备行为：
 *   首片（bit7=1 且当前无进行中的分片）→ 记下 seq/total，开始累积；
 *   中间片（bit7=1）→ 继续累积，返回成功但**不置 READY**；
 *   末片（bit7=0）→ 累积够了就拼成完整帧，走原有的六步校验。
 *
 * 🔴 累积缓冲与合成帧共用一块：payload 直接落在 offset 7，
 *    凑齐后补写 7 字节头就变成一帧完整数据，省一份 4KB 内存。
 * 🔴 seq 变了就丢弃旧分片重来：App 中途取消或断连后重发，
 *    不会把新旧内容拼在一起。 */
static uint8_t  s_chunk_frame[KF_FRAME_HEADER_SIZE + KF_CONTENT_MAX_LEN_DEFAULT];
static bool     s_chunk_active;
static uint32_t s_chunk_seq;
static uint16_t s_chunk_total;
static size_t   s_chunk_got;
static uint8_t  s_chunk_mode;

static void chunk_reset(void)
{
    s_chunk_active = false;
    s_chunk_seq = 0;
    s_chunk_total = 0;
    s_chunk_got = 0;
    s_chunk_mode = 0;
}

/* 原有的单帧处理路径。 */
static int text_input_frame(const uint8_t *frame, size_t total, uint8_t link)
{
    kf_transport_io_t io = {
        .write = kf_write_cb,
        .log = kf_log_cb,
        .now_ms = kf_now_cb,
        .ctx = NULL,
        .link = link,
        .scratch = s_scratch,
        .scratch_size = sizeof(s_scratch),
    };
    kf_transport_result_t res;
    int err = kf_transport_process(frame, total, &s_rx, &io, &res);
    if (err == KF_ERR_NONE && res.ready) {
        /* 保留模式 B 的纯 ASCII 载荷，供键序引擎逐键发送 */
        size_t n = res.frame.len;
        if (n > sizeof(s_ready_payload)) { n = sizeof(s_ready_payload); }
        memcpy(s_ready_payload, res.frame.payload, n);
        s_ready_payload_len = n;
        ble_svc_notify_status();  /* STATUS.read 变化要立刻上报 App */
    }
    return err;
}

int text_input(const uint8_t *frame, size_t total, uint8_t link)
{
    /* 短到没有帧头：交给原路径报错，保持错误码语义一致 */
    if (!frame || total < KF_FRAME_HEADER_SIZE) {
        return text_input_frame(frame, total, link);
    }

    const uint8_t mode_raw = frame[KF_FRAME_OFF_MODE];
    const bool    more     = (mode_raw & KF_FRAME_MODE_CHUNK_MORE) != 0;
    const uint32_t seq     = rd_u32_le(frame + KF_FRAME_OFF_SEQ);
    const uint16_t len     = rd_u16_le(frame + KF_FRAME_OFF_LEN);

    /* 非分片且当前没有进行中的分片：直接走单帧路径（绝大多数情况） */
    if (!more && !s_chunk_active) {
        return text_input_frame(frame, total, link);
    }

    /* 首片：或 seq 变了（上一笔分片被放弃）→ 重新开始 */
    if (!s_chunk_active || seq != s_chunk_seq) {
        if (len > KF_CONTENT_MAX_LEN_DEFAULT) {
            chunk_reset();
            return KF_ERR_TOO_LONG;
        }
        chunk_reset();
        s_chunk_active = true;
        s_chunk_seq    = seq;
        s_chunk_total  = len;
        s_chunk_mode   = (uint8_t)(mode_raw & ~KF_FRAME_MODE_CHUNK_MORE);
    }

    const size_t chunk = total - KF_FRAME_HEADER_SIZE;
    if (s_chunk_got + chunk > (size_t)s_chunk_total) {
        /* 收到的比声明的总长度还多：说明 App 侧算错了，丢弃整笔 */
        logbuf_append(KF_LV_E, KF_EVT_GENERIC_ERROR, link, seq,
                      (uint32_t)(s_chunk_got + chunk), 0,
                      KF_ERR_LEN_MISMATCH, 0x0C4);
        chunk_reset();
        return KF_ERR_LEN_MISMATCH;
    }
    memcpy(s_chunk_frame + KF_FRAME_OFF_PAYLOAD + s_chunk_got,
           frame + KF_FRAME_OFF_PAYLOAD, chunk);
    s_chunk_got += chunk;

    if (more) {
        /* 还有后续片：先不置 READY，App 继续发 */
        logbuf_append(KF_LV_I, KF_EVT_FRAME_RECEIVED, link, seq,
                      (uint32_t)s_chunk_got, (uint32_t)s_chunk_total,
                      KF_ERR_NONE, 0x0C4);
        return KF_ERR_NONE;
    }

    /* 末片：累积量必须正好等于声明总长 */
    if (s_chunk_got != (size_t)s_chunk_total) {
        logbuf_append(KF_LV_E, KF_EVT_GENERIC_ERROR, link, seq,
                      (uint32_t)s_chunk_got, (uint32_t)s_chunk_total,
                      KF_ERR_LEN_MISMATCH, 0x0C5);
        chunk_reset();
        return KF_ERR_LEN_MISMATCH;
    }

    /* 补上 7 字节帧头，变成一帧完整数据交给原路径 */
    const uint8_t hdr[KF_FRAME_HEADER_SIZE] = {
        (uint8_t)(seq), (uint8_t)(seq >> 8), (uint8_t)(seq >> 16), (uint8_t)(seq >> 24),
        (uint8_t)(s_chunk_total), (uint8_t)(s_chunk_total >> 8),
        s_chunk_mode,
    };
    memcpy(s_chunk_frame, hdr, KF_FRAME_HEADER_SIZE);
    const size_t full = KF_FRAME_HEADER_SIZE + (size_t)s_chunk_total;
    chunk_reset();   /* 先清状态再处理，避免处理期间又来一帧把状态搞乱 */
    return text_input_frame(s_chunk_frame, full, link);
}

bool transport_is_ready(void)       { return s_rx.ready; }
uint32_t transport_ready_seq(void)  { return s_rx.ready_seq; }

const uint8_t *transport_ready_payload(size_t *len)
{
    if (len) { *len = s_ready_payload_len; }
    return s_ready_payload;
}

/* 键序完成后回 IDLE。
 *
 * 🔴 必须带 expect_seq 做「比较后清除」（2026-12-10 修）。
 *
 * 原来是无条件清 READY。但键序执行期间（模式 B 敲 4KB 文本约 155 秒）
 * App 完全可能发来新的一帧：text_input() 在 BLE 任务里把 s_rx.ready 置 true、
 * ready_seq 更新、s_ready_payload 覆盖。旧任务跑完时无条件清除，
 * 会把**新帧的 READY 直接清掉** —— 新内容既没被敲出去、也不再是 READY 态，
 * 用户看到「发了新内容、状态回到 IDLE、什么都没发生」。
 *
 * 现在只有序号仍等于本任务处理的帧时才清除；若期间来了新帧，
 * 保持 READY 不动，让调用方（或下一次 go）继续处理。 */
void transport_consume_ready(uint32_t expect_seq)
{
    if (!s_rx.ready || s_rx.ready_seq != expect_seq) {
        /* 期间已换成新帧（或已被消费），不动它 */
        return;
    }
    s_rx.ready = false;
    s_ready_payload_len = 0;
    ble_svc_notify_status();
}

#endif /* KEYFERRY_HOST_TEST */
