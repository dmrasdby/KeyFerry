/* 契约 §1 六步校验单测：全部分支 + BOM/CRLF 拼装。纯 C，I/O 经回调注入。 */
#include "transport.h"
#include "protocol.h"
#include "event_codes.h"
#include <assert.h>
#include <stdio.h>
#include <string.h>

typedef struct {
    uint16_t last_evt;
    int      log_count;
    int      writes;
    uint32_t clock;
} fake_t;

static void log_cb(void *ctx, uint8_t lv, uint16_t code, uint8_t link,
                   uint32_t seq, uint32_t len, uint32_t ms, int32_t a1, int32_t a2)
{
    (void)lv; (void)link; (void)seq; (void)len; (void)ms; (void)a1; (void)a2;
    fake_t *f = (fake_t *)ctx;
    f->last_evt = code;
    f->log_count++;
}
static int write_cb(void *ctx, const uint8_t *d, size_t n)
{
    (void)d; (void)n;
    ((fake_t *)ctx)->writes++;
    return 0;
}
static uint32_t now_cb(void *ctx) { return ((fake_t *)ctx)->clock += 1; }

static size_t make_frame(uint8_t *buf, uint32_t seq, uint8_t mode,
                         const uint8_t *payload, uint16_t len)
{
    buf[0] = (uint8_t)seq; buf[1] = (uint8_t)(seq >> 8);
    buf[2] = (uint8_t)(seq >> 16); buf[3] = (uint8_t)(seq >> 24);
    buf[4] = (uint8_t)len; buf[5] = (uint8_t)(len >> 8);
    buf[6] = mode;
    memcpy(buf + 7, payload, len);
    return 7u + len;
}

int main(void)
{
    uint8_t frame[64], scratch[128];
    fake_t f = {0};
    kf_transport_io_t io = { .write = write_cb, .log = log_cb, .now_ms = now_cb,
                             .ctx = &f, .link = KF_LINK_BLE,
                             .scratch = scratch, .scratch_size = sizeof(scratch) };
    kf_rx_state_t st = { .max_len = 32, .last_seq = 0, .ready_seq = 0, .ready = false };
    kf_transport_result_t res;
    const uint8_t txt[] = "hello";

    /* 正常路径：成功并置 READY */
    size_t n = make_frame(frame, 1, KF_MODE_A, txt, 5);
    assert(kf_transport_process(frame, n, &st, &io, &res) == KF_ERR_NONE);
    assert(res.ready && st.ready && st.ready_seq == 1 && f.writes == 1);
    assert(f.last_evt == KF_EVT_ENTER_READY);

    /* 1 超长 */
    uint8_t big[64] = {0};
    n = make_frame(frame, 2, KF_MODE_A, big, 40);
    assert(kf_transport_process(frame, n, &st, &io, &res) == KF_ERR_TOO_LONG);
    assert(f.last_evt == KF_EVT_REJECT_TOO_LONG);

    /* 2 长度不符 */
    n = make_frame(frame, 2, KF_MODE_A, txt, 5);
    assert(kf_transport_process(frame, n + 1, &st, &io, &res) == KF_ERR_LEN_MISMATCH);

    /* 3 序号不递增 */
    n = make_frame(frame, 1, KF_MODE_A, txt, 5);
    assert(kf_transport_process(frame, n, &st, &io, &res) == KF_ERR_SEQ_NOT_INC);
    assert(f.last_evt == KF_EVT_REJECT_SEQ);

    /* 4 编码失败：模式 A 塞非法 UTF-8 */
    const uint8_t bad[] = { 0xFF, 0xFE };
    n = make_frame(frame, 2, KF_MODE_A, bad, 2);
    assert(kf_transport_process(frame, n, &st, &io, &res) == KF_ERR_ENCODING);

    /* 4 模式 B：纯 ASCII 通过 */
    const uint8_t vuc[] = "vuc4e2d ";
    n = make_frame(frame, 2, KF_MODE_B, vuc, 8);
    assert(kf_transport_process(frame, n, &st, &io, &res) == KF_ERR_NONE);

    /* BOM + CRLF */
    const uint8_t nl[] = "a\nb\r\nc";
    uint8_t out[32];
    size_t k = kf_build_kf_txt(nl, sizeof(nl) - 1, out, sizeof(out));
    assert(k > 3 && out[0] == 0xEF && out[1] == 0xBB && out[2] == 0xBF);
    /* 不用 GNU memmem，标准 C 逐字节找，保证 Windows/Linux 都能编译。
     * 注意 want 长度是 8（含结尾 NUL）时需 k>=8；k=7 时逐字节比较前 7 即可。 */
    const char want[] = "a\r\nb\r\nc";
    int found = 0;
    for (size_t i = 0; i + sizeof(want) - 1 <= k; i++) {
        if (memcmp(out + i, want, sizeof(want) - 1) == 0) { found = 1; break; }
    }
    assert(found);

    /* 2026-12-08 审查：接近上限且每行都是 LF 时，BOM+CRLF 展开长度翻倍，
     * scratch 必须放得下（之前按 max_len+16 分配会写盘失败）。 */
    {
        uint8_t big_scratch[3 + 2 * 64 + 16];
        kf_transport_io_t io2 = io;
        io2.scratch = big_scratch;
        io2.scratch_size = sizeof(big_scratch);
        kf_rx_state_t st2 = { .max_len = 64, .last_seq = 0, .ready_seq = 0, .ready = false };
        uint8_t lf_payload[64];
        memset(lf_payload, '\n', sizeof(lf_payload));
        n = make_frame(frame, 9, KF_MODE_A, lf_payload, 64);
        int writes_before = f.writes;
        assert(kf_transport_process(frame, n, &st2, &io2, &res) == KF_ERR_NONE);
        assert(res.ready && f.writes == writes_before + 1);
    }

    puts("test_transport OK");
    return 0;
}
