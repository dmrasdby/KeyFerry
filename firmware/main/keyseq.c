#include "keyseq.h"
#include "protocol.h"
#include "cfg.h"
#include "transport.h"

#include <string.h>
#include <stdatomic.h>   /* s_busy / s_cancel 用 atomic_bool（多任务共享，volatile 不保证原子性） */

/* 🔴 transport.h 必须在这里就引入：下面的模板展开逻辑（{payload} 分支）
 * 会用到 transport_ready_payload()。之前放在文件后半段（固件专属区），
 * 导致纯逻辑区编译时看不到声明，报 implicit declaration。 */
/* ==================== 纯逻辑：平台无关，固件与 test/host 单测共用 ==================== */

/* 单个键名 → HID usage id。只覆盖键序模板与 12 键映射会用到的名字，
 * 不追求覆盖全部 HID usage，避免固件变成码表（码表在 App 侧，契约 §12）。 */
static uint8_t key_from_name(const char *name)
{
    static const struct { const char *n; uint8_t k; } table[] = {
        {"Enter", 0x28}, {"Esc", 0x29}, {"Backspace", 0x2A}, {"Tab", 0x2B},
        {"Space", 0x2C}, {"Insert", 0x49}, {"Home", 0x4A}, {"PageUp", 0x4B},
        {"Delete", 0x4C}, {"End", 0x4D}, {"PageDown", 0x4E},
        {"Right", 0x4F}, {"Left", 0x50}, {"Down", 0x51}, {"Up", 0x52},
        {"F1", 0x3A}, {"F2", 0x3B}, {"F3", 0x3C}, {"F4", 0x3D},
        {"F5", 0x3E}, {"F6", 0x3F}, {"F7", 0x40}, {"F8", 0x41},
        {"F9", 0x42}, {"F10", 0x43}, {"F11", 0x44}, {"F12", 0x45},
        {"NumLock", 0x53}, {"CapsLock", 0x39},
    };
    for (size_t i = 0; i < sizeof(table) / sizeof(table[0]); ++i) {
        if (strcmp(name, table[i].n) == 0) return table[i].k;
    }
    if (name[0] >= 'A' && name[0] <= 'Z' && name[1] == '\0') return (uint8_t)(0x04 + (name[0] - 'A'));
    if (name[0] >= '1' && name[0] <= '9' && name[1] == '\0') return (uint8_t)(0x1E + (name[0] - '1'));
    if (name[0] == '0' && name[1] == '\0') return 0x27;
    return 0;
}

static uint8_t mod_from_name(const char *name)
{
    if (!strcmp(name, "Ctrl") || !strcmp(name, "Control") || !strcmp(name, "LCtrl")) return KF_MOD_LCTRL;
    if (!strcmp(name, "Shift") || !strcmp(name, "LShift")) return KF_MOD_LSHIFT;
    if (!strcmp(name, "Alt") || !strcmp(name, "LAlt")) return KF_MOD_LALT;
    if (!strcmp(name, "Win") || !strcmp(name, "GUI") || !strcmp(name, "Meta") || !strcmp(name, "LWin")) return KF_MOD_LGUI;
    if (!strcmp(name, "RCtrl")) return KF_MOD_RCTRL;
    if (!strcmp(name, "RShift")) return KF_MOD_RSHIFT;
    if (!strcmp(name, "RAlt")) return KF_MOD_RALT;
    return 0;
}

bool kf_parse_wait(const char *tok, uint16_t *out_ms)
{
    if (!tok || tok[0] != 'W' || tok[1] == '\0') return false;
    uint32_t v = 0;
    for (const char *p = tok + 1; *p; ++p) {
        if (*p < '0' || *p > '9') return false;
        v = v * 10u + (uint32_t)(*p - '0');
        if (v > 65535u) return false;
    }
    if (out_ms) *out_ms = (uint16_t)v;
    return true;
}

bool kf_parse_combo(const char *tok, uint8_t *out_mod, uint8_t *out_key)
{
    if (!tok || !*tok) return false;
    /* 档位命令含空格，不该被误判成组合键；组合键 token 里不允许空白 */
    for (const char *p = tok; *p; ++p) {
        if (*p == ' ' || *p == '\t') return false;
    }

    char seg[5][16];
    int nseg = 0;
    const char *start = tok;
    for (const char *q = tok;; ++q) {
        if (*q == '+' || *q == '\0') {
            size_t l = (size_t)(q - start);
            if (nseg >= 5 || l == 0 || l >= sizeof(seg[0])) return false;
            memcpy(seg[nseg], start, l);
            seg[nseg][l] = '\0';
            nseg++;
            if (*q == '\0') break;
            start = q + 1;
        }
    }

    uint8_t mod = 0;
    for (int i = 0; i < nseg - 1; ++i) {
        uint8_t m = mod_from_name(seg[i]);
        if (m == 0) return false;   /* 非修饰键出现在前缀位置，判为裸串 */
        mod |= m;
    }
    /* 🔴 单个修饰键（如 `Shift`）表示「单独按一下这个修饰键」。
     * 用途：切换输入法中英文状态（2026-12-09 新增）。
     *
     * 为什么需要：目标机只装了中文输入法时，HID 敲的英文字母会被 IME
     * 当拼音吃掉（`-c "gc` → `吃"刚才`），整条命令失效。
     * 微软拼音等主流 IME 用 Shift 单击切换中英文，先按一下 Shift
     * 就能让后续字母直接输出。
     *
     * 实现：mod 设成该修饰键、key 设 0，执行时发 {mod, 0, ...} 报告
     * 即「按住修饰键再松开」，等于单击。 */
    if (nseg == 1) {
        uint8_t lone = mod_from_name(seg[0]);
        if (lone != 0) {
            if (out_mod) *out_mod = lone;
            if (out_key) *out_key = 0;
            return true;
        }
    }
    uint8_t key = key_from_name(seg[nseg - 1]);
    if (key == 0) return false;
    if (out_mod) *out_mod = mod;
    if (out_key) *out_key = key;
    return true;
}

/* 可打印 ASCII → HID usage id + 是否需要 Shift。
 * 模式 B 的 vuc 串与档位命令都只走这里，固件不认识任何中文或码点。 */
uint8_t kf_ascii_to_hid(char c, uint8_t *out_mod)
{
    uint8_t mod = 0;
    uint8_t k = 0;
    if (c >= 'a' && c <= 'z') {
        k = (uint8_t)(0x04 + (c - 'a'));
    } else if (c >= 'A' && c <= 'Z') {
        k = (uint8_t)(0x04 + (c - 'A'));
        mod = KF_MOD_LSHIFT;
    } else if (c >= '1' && c <= '9') {
        k = (uint8_t)(0x1E + (c - '1'));
    } else if (c == '0') {
        k = 0x27;
    } else if (c == ' ') {
        k = KF_HID_SPACE;
    } else {
        static const struct { char c; uint8_t k; uint8_t mod; } map[] = {
            {'!',0x1E,KF_MOD_LSHIFT}, {'"',0x34,KF_MOD_LSHIFT}, {'#',0x20,KF_MOD_LSHIFT},
            {'$',0x21,KF_MOD_LSHIFT}, {'%',0x22,KF_MOD_LSHIFT}, {'&',0x24,KF_MOD_LSHIFT},
            {'\'',0x34,0}, {'(',0x26,KF_MOD_LSHIFT}, {')',0x27,KF_MOD_LSHIFT},
            {'*',0x25,KF_MOD_LSHIFT}, {'+',0x2E,KF_MOD_LSHIFT}, {',',0x36,0},
            {'-',0x2D,0}, {'.',0x37,0}, {'/',0x38,0}, {':',0x33,KF_MOD_LSHIFT},
            {';',0x33,0}, {'<',0x36,KF_MOD_LSHIFT}, {'=',0x2E,0},
            {'>',0x37,KF_MOD_LSHIFT}, {'?',0x38,KF_MOD_LSHIFT}, {'@',0x1F,KF_MOD_LSHIFT},
            {'[',0x2F,0}, {'\\',0x31,0}, {']',0x30,0}, {'^',0x23,KF_MOD_LSHIFT},
            {'_',0x2D,KF_MOD_LSHIFT}, {'`',0x35,0}, {'{',0x2F,KF_MOD_LSHIFT},
            {'|',0x31,KF_MOD_LSHIFT}, {'}',0x30,KF_MOD_LSHIFT}, {'~',0x35,KF_MOD_LSHIFT},
        };
        for (size_t i = 0; i < sizeof(map) / sizeof(map[0]); ++i) {
            if (map[i].c == c) { k = map[i].k; mod = map[i].mod; break; }
        }
    }
    if (out_mod) *out_mod = mod;
    return k;
}

/* 档位 → 实际要敲的命令。
 *
 * 2026-12-11 改动：
 *   1. 删除旧 P3（它和 P1 完全相同，纯粹是历史遗留）；现 P3 是热键档
 *   2. P2 的盘符改成运行时可配（{drive} 占位符）
 *   3. 删除 UART 档（前提自相矛盾）；纯键盘 P5 → P4
 *
 * 🔴 {drive} 替换为什么用 static 缓冲区：
 *   返回值会被 expand_append_text() 立刻 memcpy 进 textbuf，
 *   不会跨调用持有，所以 static 安全。用栈数组每次开 32 字节反而浪费。
 *   注意：同一表达式里不能调用本函数两次（会互相覆盖），
 *   实际只有一个调用点，安全。
 */
const char *kf_profile_cmd(const char *profile)
{
    (void)profile;
    /* 三种「敲命令摆渡」档位（CMD安装 / CMD盘符 / Helper运行）已整体删除，
     * 现在只剩「直接输入」（GBK/VUC/UNICODE），模板一律是
     * `W400|{payload_direct}`，不含 {profile_cmd}。
     *
     * 返回空串（不是 NULL）：空串在 kf_keyseq_expand 里表示「该段替换为空」，
     * 而 NULL 会让调用方跳过整段，两者行为不同。保留函数是为了让展开逻辑与
     * host 单测无需大改。 */
    return "";
}

/* 追加一个 TEXT 步：内容拼进 textbuf，step 只记偏移与长度，避免每步都分配内存。 */
static int expand_append_text(kf_step_t *steps, int max_steps, int *ns,
                              char *textbuf, size_t textbuf_size, size_t *tw,
                              const char *s)
{
    if (!s || s[0] == '\0') return 0;  /* 空串 = 该段替换为空，不产生 step */
    /* 🔴 不再用 strlen：模式 B 的 payload 是不带 NUL 的字节数组，strlen 会越界读
     *（2026-12-08 审查）。这里只接受已由调用方保证 NUL 结尾的 C 串。 */
    size_t l = strlen(s);
    if (*ns >= max_steps) return -1;
    if (*tw + l > textbuf_size || l > 0xFFFFu) return -2;
    memcpy(textbuf + *tw, s, l);
    kf_step_t *st = &steps[*ns];
    memset(st, 0, sizeof(*st));
    st->kind = KF_STEP_TEXT;
    st->text_off = (uint16_t)*tw;
    st->text_len = (uint16_t)l;
    *tw += l;
    (*ns)++;
    return 0;
}

int kf_keyseq_expand(const char *tpl,
                     const char *profile_cmd,
                     const char *ascii_seq,
                     kf_step_t *steps, int max_steps,
                     char *textbuf, size_t textbuf_size,
                     int *out_nsteps, size_t *out_textlen)
{
    if (!tpl || !steps || max_steps <= 0 || !textbuf || textbuf_size == 0) return -3;
    int ns = 0;
    size_t tw = 0;
    const char *p = tpl;

    while (*p) {
        const char *bar = strchr(p, '|');
        size_t tlen = bar ? (size_t)(bar - p) : strlen(p);
        char tok[256];
        if (tlen == 0) {
            /* 连续分隔符：跳过空段，不改变语义 */
        } else if (tlen >= sizeof(tok)) {
            return -2;
        } else {
            memcpy(tok, p, tlen);
            tok[tlen] = '\0';
            int rc = 0;
            if (strcmp(tok, KF_KEYSEQ_PLACEHOLDER) == 0) {
                if (profile_cmd && profile_cmd[0]) {
                    /* 模式 A：档位命令（cmd 自定位）作为一段 ASCII 文本逐键发 */
                    rc = expand_append_text(steps, max_steps, &ns, textbuf, textbuf_size, &tw, profile_cmd);
                } else {
                    /* 模式 B：档位命令替换为空，改把 payload 当纯 ASCII 键序逐键发。
                     * 固件完全不解析 vuc/码点，编码在 App 侧完成（契约 §12）。 */
                    rc = expand_append_text(steps, max_steps, &ns, textbuf, textbuf_size, &tw, ascii_seq);
                }
            } else if (strcmp(tok, KF_KEYSEQ_PLACEHOLDER_DIRECT) == 0) {
                /* {payload_direct}：直接输入。不生成 TEXT 步骤，生成 DIRECT 步骤，
                 * 执行时逐字符处理（ASCII 直发、非 ASCII 走 Alt 码指令）。
                 * payload 来自 transport_ready_payload（不是 NUL 结尾的 C 串）。 */
#ifdef KEYFERRY_HOST_TEST
                {
                    size_t l = ascii_seq ? strlen(ascii_seq) : 0;
                    if (l > 0) {
                        if (ns >= max_steps) return -1;
                        if (tw + l > textbuf_size || l > 0xFFFFu) return -2;
                        memcpy(textbuf + tw, ascii_seq, l);
                        kf_step_t *st = &steps[ns];
                        memset(st, 0, sizeof(*st));
                        st->kind = KF_STEP_DIRECT;
                        st->text_off = (uint16_t)tw;
                        st->text_len = (uint16_t)l;
                        tw += l;
                        ns++;
                    }
                }
#else
                {
                    size_t pl_len = 0;
                    const uint8_t *pl = transport_ready_payload(&pl_len);
                    if (pl && pl_len > 0) {
                        size_t n = pl_len;
                        if (n > KF_CONTENT_MAX_LEN_DEFAULT) n = KF_CONTENT_MAX_LEN_DEFAULT;
                        if (ns >= max_steps) return -1;
                        if (tw + n > textbuf_size || n > 0xFFFFu) return -2;
                        memcpy(textbuf + tw, pl, n);
                        kf_step_t *st = &steps[ns];
                        memset(st, 0, sizeof(*st));
                        st->kind = KF_STEP_DIRECT;
                        st->text_off = (uint16_t)tw;
                        st->text_len = (uint16_t)n;
                        tw += n;
                        ns++;
                    }
                }
#endif
            } else if (strcmp(tok, KF_KEYSEQ_PLACEHOLDER_PAYLOAD) == 0) {
                /* {payload}：直接输入模式 —— 把用户发来的内容原样逐键敲出。
                 * 不打开记事本、不碰剪贴板，就在当前光标处打字。
                 * 只支持 ASCII 可打印字符（HID 键码表覆盖不到中文）；
                 * 含中文时 App 会改用剪贴板档（P1/P2/P3）。
                 *
                 * 本函数在 host 单测里也会编译，那时没有 transport 层，
                 * 由 KEYFERRY_HOST_TEST 挡掉（payload 通过 ascii_seq 传入）。 */
#ifdef KEYFERRY_HOST_TEST
                rc = expand_append_text(steps, max_steps, &ns, textbuf, textbuf_size,
                                        &tw, ascii_seq);
#else
                {
                    size_t pl_len = 0;
                    const uint8_t *pl = transport_ready_payload(&pl_len);
                    if (pl && pl_len > 0) {
                        /* payload 不是以 NUL 结尾的 C 串，拷到 static 缓冲再追加。
                         * 用 static 是因为 s_textbuf 已有 4KB+，栈上再放一份会爆。 */
                        static char tmp_payload[KF_CONTENT_MAX_LEN_DEFAULT + 1];
                        size_t n = pl_len;
                        if (n > KF_CONTENT_MAX_LEN_DEFAULT) n = KF_CONTENT_MAX_LEN_DEFAULT;
                        memcpy(tmp_payload, pl, n);
                        tmp_payload[n] = '\0';
                        rc = expand_append_text(steps, max_steps, &ns, textbuf, textbuf_size,
                                                &tw, tmp_payload);
                    }
                }
#endif
            } else {
                uint16_t ms;
                uint8_t mod, key;
                if (kf_parse_wait(tok, &ms)) {
                    if (ns >= max_steps) return -1;
                    kf_step_t *st = &steps[ns];
                    memset(st, 0, sizeof(*st));
                    st->kind = KF_STEP_WAIT;
                    st->wait_ms = ms;
                    ns++;
                } else if (kf_parse_combo(tok, &mod, &key)) {
                    if (ns >= max_steps) return -1;
                    kf_step_t *st = &steps[ns];
                    memset(st, 0, sizeof(*st));
                    st->kind = KF_STEP_COMBO;
                    st->modifier = mod;
                    st->keycode = key;
                    ns++;
                } else {
                    /* 既不是等待也不是组合键 → 当作裸 ASCII 串逐键发，给自定义模板留余地 */
                    rc = expand_append_text(steps, max_steps, &ns, textbuf, textbuf_size, &tw, tok);
                }
            }
            if (rc != 0) return rc;
        }
        if (!bar) break;
        p = bar + 1;
    }

    if (out_nsteps) *out_nsteps = ns;
    if (out_textlen) *out_textlen = tw;
    return 0;
}

/* ==================== IDF 侧：节奏、模式分派、GO / CANCEL ==================== */
#ifndef KEYFERRY_HOST_TEST

#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include "esp_log.h"
#include "usb_device.h"
#include "logbuf.h"
#include "event_codes.h"
#include "ble_svc.h"

static const char *TAG = "keyseq";
static atomic_bool s_busy;
static atomic_bool s_cancel;
/* 展开缓冲区用 static 而非栈：默认模板展开后含约 90 字符档位命令，
 * 模式 B 的 payload 可达 4KB，放栈上会挤爆 app_main 任务栈。 */
static kf_step_t s_steps[64];
static char      s_textbuf[KF_CONTENT_MAX_LEN_DEFAULT + 256];

void keyseq_init(void)
{
    atomic_store(&s_busy, false);
    atomic_store(&s_cancel, false);
}

bool keyseq_is_busy(void) { return atomic_load(&s_busy); }

void keyseq_cancel(void)
{
    if (atomic_load(&s_busy)) { atomic_store(&s_cancel, true); }
}

int keyseq_send_ascii(const char *s, size_t n)
{
    if (!s) return 0;
    uint32_t delay = cfg_get_u32(KF_CFG_KEY_DELAY, KF_DEFAULT_KEY_DELAY_MS);
    /* 🔴 CapsLock 补偿（2026-12-09 新增）。
     *
     * HID 键盘发「Shift+字母」得到大写还是小写，取决于主机 CapsLock：
     *   CapsLock 关：Shift+字母 → 大写，裸字母 → 小写（正常）
     *   CapsLock 开：Shift+字母 → 小写，裸字母 → 大写（完全反了）
     *
     * 所以 CapsLock 开时要把待发字符的大小写先翻转，
     * 经过主机再反一次，最终输出才与原文一致。
     *
     * 例：原文 "Hello"，CapsLock 开
     *   H → 翻成 h → kf_ascii_to_hid('h') 不带 Shift → 主机 CapsLock 开 → 输出 H ✅
     *   e → 翻成 E → kf_ascii_to_hid('E') 带 Shift → 主机 CapsLock 开 → 输出 e ✅
     *
     * 只影响字母，数字/符号/组合键不受 CapsLock 影响，不动。 */
    bool caps = usb_device_caps_lock();
    int nfail = 0;
    for (size_t i = 0; i < n; ++i) {
        char ch = s[i];
        if (caps) {
            if (ch >= 'a' && ch <= 'z')      { ch = (char)(ch - 'a' + 'A'); }
            else if (ch >= 'A' && ch <= 'Z') { ch = (char)(ch - 'A' + 'a'); }
        }
        uint8_t mod = 0;
        uint8_t kc = kf_ascii_to_hid(ch, &mod);
        if (kc == 0) continue;   /* 不支持的字节跳过，不静默改写内容语义 */
        /* usb_device_send_key 内部已经是「按下 → 等 8ms → 松开 → 再等 4ms」的完整周期，
         * 🔴 不要再补一次 usb_device_send_key(0,0)：那样每字符会多一个空报告，
         * 在 USB 供电吃紧时更容易触发主机重枚举（真机 2026-12-08 实测掉线）。 */
        if (usb_device_send_key(mod, kc) != 0) { nfail++; }
        vTaskDelay(pdMS_TO_TICKS(delay));
    }
    return nfail;
}

/* ---- 直接输入：Alt + 小键盘十进制码 ----
 *
 * 原理：Windows 里按住 Alt、用小键盘敲十进制数字、松开 Alt，会插入一个字符。
 * 数字按**系统代码页**解释（中文 Windows 是 GBK），所以：
 *   我 (U+6211) → GBK CE D2 → 十进制 52946 → Alt+52946
 *
 * 🔴 三个硬前提，缺一不可：
 *   1. NumLock 必须开。关着时小键盘发的是方向键，Alt 码完全不生效。
 *      主机通过 HID OUTPUT 报告下发 LED 状态，我们据此校正。
 *   2. 必须发**小键盘**扫描码（0x59-0x61 / 0x62），主键盘上排数字无效。
 *   3. 目标程序必须支持 Alt 码。记事本/Word/多数原生程序支持；
 *      部分 Electron / 游戏 / 自绘控件不支持 —— 这是 Windows 侧的限制，
 *      不是固件能解决的。所以这是「尽力而为」的兜底档，不是精确通道。
 *
 * 🔴 编码在 App 侧完成（见 App 的 AltCodec）：固件不认识任何码表，
 *    只接收「已经是十进制数字的指令流」，因此不占 flash。
 */
/* 直接输入：逐字符处理。
 * 指令流格式（App 侧生成，全 ASCII）：
 *   普通可打印 ASCII → 直接出现在流里
 *   '\x01' <十进制码> '\x02' → 一个 Alt 码字符（码是 1..7 位数字）
 *   '\x03'                    → 换行（Enter）
 *
 * 用 0x01/0x02 包住数字，是为了让「文本里的数字」和「Alt 码」不混淆。 */
static int keyseq_send_direct(const char *s, size_t n, uint32_t key_delay)
{
    int nfail = 0;
    /* 换行方式：enter=直接回车；shift_enter=Shift+回车（有的软件回车=发送） */
    char nl_mode[16];
    cfg_get_str(KF_CFG_NEWLINE_MODE, nl_mode, sizeof(nl_mode), "enter");
    uint8_t nl_mod = 0;
    if (strcmp(nl_mode, "shift_enter") == 0) nl_mod = KF_MOD_LSHIFT;
    else if (strcmp(nl_mode, "ctrl_enter") == 0) nl_mod = KF_MOD_LCTRL;
    else if (strcmp(nl_mode, "alt_enter") == 0) nl_mod = KF_MOD_LALT;
    uint32_t special_delay = cfg_get_u32(KF_CFG_SPECIAL_DELAY, 60);
    for (size_t i = 0; i < n; ++i) {
        if (atomic_load(&s_cancel)) { break; }   /* 逐字检查取消 → 支持中途「停止」 */
        unsigned char ch = (unsigned char)s[i];
        if (ch == 0x01) {
            /* Alt 码：读到 0x02 为止 */
            uint32_t code = 0;
            size_t j = i + 1;
            while (j < n && s[j] != 0x02) {
                if (s[j] >= '0' && s[j] <= '9') {
                    code = code * 10u + (uint32_t)(s[j] - '0');
                    if (code > 1114111u) { code = 1114111u; }   /* 防溢出，钳到 U+10FFFF */
                }
                ++j;
            }
            if (j < n) { i = j; } else { i = n; }
            if (usb_device_send_alt_code(code, key_delay) != 0) { nfail++; }
        } else if (ch == 0x03) {
            if (usb_device_send_key(nl_mod, KF_HID_ENTER) != 0) { nfail++; }
            vTaskDelay(pdMS_TO_TICKS(key_delay + 30));   /* 回车多留 30ms，避免和下一字符合并丢换行 */
        } else if (ch == 0x04) {
            /* 特殊按键/组合键：读到 0x02 为止，用组合键解析器（支持 Ctrl+Shift+Tab 等）。 */
            char nm[32]; size_t nl = 0; size_t j = i + 1;
            while (j < n && s[j] != 0x02 && nl < sizeof(nm) - 1) { nm[nl++] = s[j]; ++j; }
            nm[nl] = '\0';
            if (j < n) { i = j; } else { i = n; }
            uint8_t kmod = 0, kkey = 0;
            if (kf_parse_combo(nm, &kmod, &kkey)) {
                if (usb_device_send_key(kmod, kkey) != 0) { nfail++; }
                vTaskDelay(pdMS_TO_TICKS(special_delay));
            }
        } else if (ch >= 0x20 && ch <= 0x7E) {
            uint8_t mod = 0;
            uint8_t kc = kf_ascii_to_hid((char)ch, &mod);
            if (kc != 0) {
                if (usb_device_send_key(mod, kc) != 0) { nfail++; }
                vTaskDelay(pdMS_TO_TICKS(key_delay));
            }
        }
        /* 其它控制字节忽略 */
    }
    return nfail;
}

/* 真正执行键序的循环。🔴 必须跑在独立任务里，不能留在 BLE GATT 写回调：
 * 一条 P2 档键序约 90 个字符 × (15ms 间隔 + 8ms 按下/松开) ≈ 2 秒，
 * 若在 NimBLE host 任务（栈 4096、同时还要收发 ATT 包）里同步跑，
 * 会卡住协议栈 → 手机侧表现为「发了 go 就没响应 / 连接超时」。
 * 真机实测（2026-12-08）确认过这个现象。 */
static void keyseq_task(void *arg)
{
    (void)arg;

    /* 🔴 记下本任务要处理的是哪一帧（2026-12-10 新增）。
     * 键序执行期间（模式 B 敲 4KB 约 155 秒）App 可能发来新帧，
     * 收尾时必须用这个 seq 做「比较后清除」，否则会把新帧的 READY 清掉。 */
    const uint32_t my_seq = transport_ready_seq();

    char tpl[256], mode[8], profile[8];
    cfg_get_str(KF_CFG_KEYSEQ_TPL, tpl, sizeof(tpl), KF_KEYSEQ_TPL_DEFAULT);
    cfg_get_str(KF_CFG_MODE, mode, sizeof(mode), KF_DEFAULT_MODE);
    cfg_get_str(KF_CFG_PROFILE, profile, sizeof(profile), KF_DEFAULT_PROFILE);




    /* 诊断：确认任务里读到的模板/模式/档位（2026-12-10 加）。
     * 🔴 用独立事件码 3011：原来和「展开结果」共用 3010，
     *    排查「展开只有 1 步」时分不清是哪一条。
     * a1=tpl 长度，ms=mode[0] 码点，len=profile[0] 码点。
     * 只记元数据，绝不记模板内容。 */
    logbuf_append(KF_LV_I, KF_EVT_KEYSEQ_INPUT, KF_LINK_FW,
                  0, (uint32_t)(unsigned char)profile[0],
                  (uint32_t)(unsigned char)mode[0],
                  (int32_t)strlen(tpl), 0);

    const char *profile_cmd = NULL;
    const char *ascii_seq = NULL;
    const char *use_tpl = tpl;
    if (mode[0] == 'B') {
        /* 模式 B 不打开记事本：档位段替换为空，payload 已是 vuc ASCII 键序，逐键发。
         * 🔴 transport_ready_payload 返回不带 NUL 的原始字节数组，必须先拷到
         *    带 NUL 的缓冲，否则 expand_append_text 里的 strlen 会越界读。 */
        profile_cmd = NULL;
        {
            size_t pl_len = 0;
            const uint8_t *pl = transport_ready_payload(&pl_len);
            static char tmp_payload[KF_CONTENT_MAX_LEN_DEFAULT + 1];
            size_t n = pl_len;
            if (n > KF_CONTENT_MAX_LEN_DEFAULT) n = KF_CONTENT_MAX_LEN_DEFAULT;
            if (pl && n > 0) {
                memcpy(tmp_payload, pl, n);
                tmp_payload[n] = '\0';
                ascii_seq = tmp_payload;
            }
        }
        use_tpl = KF_KEYSEQ_TPL_MODE_B;
    } else {
        profile_cmd = kf_profile_cmd(profile);
    }

    int nsteps = 0;
    size_t textlen = 0;
    int rc = kf_keyseq_expand(use_tpl, profile_cmd, ascii_seq,
                              s_steps, 64, s_textbuf, sizeof(s_textbuf),
                              &nsteps, &textlen);
    /* 诊断：展开后有多少步、多少字节待敲。只记元数据，绝不记正文。 */
    logbuf_append(KF_LV_I, KF_EVT_KEYSEQ_EXPAND, KF_LINK_FW,
                  transport_ready_seq(), (uint32_t)textlen, 0, nsteps, rc);
    if (rc != 0) {
        ESP_LOGE(TAG, "模板展开失败 rc=%d", rc);
        logbuf_append(KF_LV_E, KF_EVT_KEYSEQ_STEP_FAIL, KF_LINK_FW,
                      transport_ready_seq(), 0, 0, rc, 0);
        atomic_store(&s_busy, false);
        vTaskDelete(NULL);
    }

    uint32_t key_delay = cfg_get_u32(KF_CFG_KEY_DELAY, KF_DEFAULT_KEY_DELAY_MS);
    bool cancelled = false;
    int nfail = 0;   /* 按键上报失败的次数，用于诊断"键序跑完但没输出" */
    for (int i = 0; i < nsteps; ++i) {
        if (atomic_load(&s_cancel)) { cancelled = true; break; }
        kf_step_t *st = &s_steps[i];
        if (st->kind == KF_STEP_WAIT) {
            vTaskDelay(pdMS_TO_TICKS(st->wait_ms));
        } else if (st->kind == KF_STEP_COMBO) {
            if (usb_device_send_key(st->modifier, st->keycode) != 0) { nfail++; }
            vTaskDelay(pdMS_TO_TICKS(key_delay));
            /* 🔴 不补 usb_device_send_key(0,0)：usb_device_send_key 内部已经
             * 发过松开报告，再补一次会让每字符多一个空报告，USB 供电吃紧时
             * 更容易触发主机重枚举（真机 2026-12-08 实测掉线）。 */
        } else if (st->kind == KF_STEP_TEXT) {
            nfail += keyseq_send_ascii(s_textbuf + st->text_off, st->text_len);
        } else if (st->kind == KF_STEP_DIRECT) {
            nfail += keyseq_send_direct(s_textbuf + st->text_off, st->text_len, key_delay);
        } else {
            logbuf_append(KF_LV_E, KF_EVT_KEYSEQ_STEP_FAIL, KF_LINK_FW,
                          transport_ready_seq(), 0, 0, i, 0);
        }
    }
    /* 🔴 收尾前必须等最后一份 HID 报告真正被主机取走（2026-12-10 修「末尾丢字」）。
     *
     * 原因：tud_hid_n_report() 返回 true 只代表「已入队」，不代表主机收到了。
     * 原来紧接着就做 logbuf_append()（可能触发 4KB flash 擦除，S3 上擦除期间
     * flash cache 冻结、tud_task 完全停摆数十毫秒），以及 BLE Notify。
     * 在这段冻结窗口里，若主机侧发生任何 USB 事件（复位/重枚举），
     * 已入队的最后一份报告会被清掉 —— 表现为「末尾偶发少一个字」。
     *
     * 中间字符丢了能靠下一个字符的 press 报告隐式释放兜底，
     * 只有最后一个字符没有后续报告，所以只有末尾会丢。
     *
     * 这里用 usb_device_flush_hid() 等端点空闲（内部有超时，不会卡死）。 */
    (void)usb_device_flush_hid();

    /* 诊断：按键失败次数。0 说明 USB 上报正常，"没输出"就是主机侧问题。 */
    logbuf_append(nfail ? KF_LV_W : KF_LV_I, KF_EVT_KEYSEQ_EXPAND, KF_LINK_FW,
                  transport_ready_seq(), 0, 0, nfail, 0xFFFF);

    atomic_store(&s_busy, false);
    ble_svc_notify_status();   /* busy=false（含取消分支，否则 App 一直以为在输入） */
    if (cancelled) {
        logbuf_append(KF_LV_W, KF_EVT_KEYSEQ_USER_CANCEL, KF_LINK_FW,
                      transport_ready_seq(), 0, 0, 0, 0);
        vTaskDelete(NULL);   /* 取消回到 READY，不消费内容（契约 §4 cancel） */
        return;
    }
    logbuf_append(KF_LV_I, KF_EVT_KEYSEQ_DONE, KF_LINK_FW,
                  transport_ready_seq(), 0, 0, 0, 0);
    transport_consume_ready(my_seq);   /* 搬运完成回 IDLE，避免重复搬运旧内容 */
    vTaskDelete(NULL);
}

/* 只做前置校验并起任务，立即返回 —— 调用方是 BLE GATT 写回调，绝不能阻塞。 */
int keyseq_go(void)
{
    if (!transport_is_ready()) {
        logbuf_append(KF_LV_W, KF_EVT_GO_REJECT_NOT_READY, KF_LINK_FW,
                      0, 0, 0, KF_ERR_NOT_READY, 0);
        return KF_ERR_NOT_READY;   /* 只有 READY 态允许触发，防止打开旧内容（契约 §1） */
    }
    /* 🔴 「检查 + 置位」必须原子（2026-12-10 修）。
     *
     * 原来写的是 `if (s_busy) return BUSY; s_busy = true;` —— 这是典型的
     * TOCTOU 竞态：两个上下文（NimBLE host 任务、未来的 GPIO 扫描任务）
     * 可以同时通过检查，各自 xTaskCreate 一个 keyseq_task，
     * 两个任务共用同一份 s_steps / s_textbuf / tmp_payload，
     * 后一个的模板展开会在前一个正在逐字发送时把它覆盖 → 输出截断或串台。
     *
     * 用 C11 原子 CAS 把两步合成一步。s_busy 也从 volatile bool 改成
     * atomic_bool（volatile 只防编译器优化，不保证原子性）。 */
    bool expected = false;
    if (!atomic_compare_exchange_strong(&s_busy, &expected, true)) {
        return KF_ERR_KEYSEQ_BUSY;
    }
    atomic_store(&s_cancel, false);
    ble_svc_notify_status();   /* 让 App 立刻看到 busy=true（用于「停止」按钮） */
    logbuf_append(KF_LV_I, KF_EVT_KEYSEQ_START, KF_LINK_FW,
                  transport_ready_seq(), 0, 0, 0, 0);

    /* 键序任务栈 4096：s_steps / s_textbuf 都是 static，任务里只用少量局部变量。
     * 优先级低于 BLE/WiFi，避免抢走协议栈 CPU；跑完自行 vTaskDelete。 */
    if (xTaskCreate(keyseq_task, "kf_keyseq", 4096, NULL, 5, NULL) != pdPASS) {
        ESP_LOGE(TAG, "键序任务创建失败");
        atomic_store(&s_busy, false);
        return KF_ERR_UNKNOWN;
    }
    return 0;
}

#endif /* KEYFERRY_HOST_TEST */

