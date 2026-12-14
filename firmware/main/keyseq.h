#ifndef KF_KEYSEQ_H
#define KF_KEYSEQ_H

#include <stdint.h>
#include <stdbool.h>
#include <stddef.h>

/* 键序引擎：模板展开（纯 C，可 host 测）+ 节奏 / 模式 A·B 分派 / GO·CANCEL（IDF 侧）。
 * 契约 §8：模板只含 ASCII；| 分隔；W<n> 等待 n 毫秒；Ctrl+A 等为组合键；
 * {profile_cmd} 在模式 A 展开为 P1/P2/P3 档位命令，模式 B 时该档位命令替换为空，
 * 改把 payload 当纯 ASCII 键序逐键发送（vuc 编码在 App 侧完成，固件不存码表、不做中文处理）。
 *
 * 取舍：固件只认字节流，逐字节转 HID 键码；payload 的语义（码点、拼音串）一概不解析。 */

typedef enum {
    KF_STEP_WAIT = 0,   /* W<n> */
    KF_STEP_COMBO,      /* 组合键 / 单键 */
    KF_STEP_TEXT,       /* 一串 ASCII 逐键发（档位命令、模式 B 的 vuc 串、自定义裸串） */
    KF_STEP_DIRECT,     /* 直接输入：把内容逐字敲出，非 ASCII 走 Alt 码（{payload_direct}） */
} kf_step_kind_t;

typedef struct {
    uint8_t  kind;      /* kf_step_kind_t */
    uint8_t  modifier;  /* KF_STEP_COMBO：HID 键盘 report 第 0 字节修饰键位 */
    uint8_t  keycode;   /* KF_STEP_COMBO：HID usage id */
    uint16_t wait_ms;   /* KF_STEP_WAIT */
    uint16_t text_off;  /* KF_STEP_TEXT：在展开 textbuf 中的偏移 */
    uint16_t text_len;  /* KF_STEP_TEXT：字节数 */
} kf_step_t;

/* HID 1.11 修饰键位（键盘 report byte0） */
#define KF_MOD_LCTRL  0x01
#define KF_MOD_LSHIFT 0x02
#define KF_MOD_LALT   0x04
#define KF_MOD_LGUI   0x08
#define KF_MOD_RCTRL  0x10
#define KF_MOD_RSHIFT 0x20
#define KF_MOD_RALT   0x40
#define KF_MOD_RGUI   0x80

/* 常用 HID usage id，供组合键解析与测试核对 */
/* 小键盘数字（Alt 码必须走小键盘，主键盘上排数字无效） */
#define KF_HID_KP_0      0x62
#define KF_HID_KP_1      0x59
#define KF_HID_KP_2      0x5A
#define KF_HID_KP_3      0x5B
#define KF_HID_KP_4      0x5C
#define KF_HID_KP_5      0x5D
#define KF_HID_KP_6      0x5E
#define KF_HID_KP_7      0x5F
#define KF_HID_KP_8      0x60
#define KF_HID_KP_9      0x61
#define KF_HID_KP_ENTER  0x58

#define KF_HID_ENTER     0x28
#define KF_HID_ESC       0x29
#define KF_HID_BACKSPACE 0x2A
#define KF_HID_TAB       0x2B
#define KF_HID_SPACE     0x2C
#define KF_HID_F1        0x3A
#define KF_HID_F4        0x3D
#define KF_HID_F12       0x45

/* 纯函数：解析 W<n> / 组合键 / 展开模板 / ASCII→HID */
bool        kf_parse_wait(const char *tok, uint16_t *out_ms);
bool        kf_parse_combo(const char *tok, uint8_t *out_mod, uint8_t *out_key);
int         kf_keyseq_expand(const char *tpl,
                             const char *profile_cmd,  /* NULL 或 "" = 模式 B：档位段不生成 notepad/cmd 命令 */
                             const char *ascii_seq,     /* 模式 B 的 payload（纯 ASCII）；NULL 表示无 */
                             kf_step_t *steps, int max_steps,
                             char *textbuf, size_t textbuf_size,
                             int *out_nsteps, size_t *out_textlen);
const char *kf_profile_cmd(const char *profile);
uint8_t     kf_ascii_to_hid(char c, uint8_t *out_mod);  /* 返回 HID usage id，0 表示不支持；out_mod 带 Shift 位 */

#ifndef KEYFERRY_HOST_TEST
/* IDF 侧：状态机编排（只有 READY 态允许 GO，见契约 §1 / §4） */
void keyseq_init(void);
int  keyseq_go(void);       /* 返回 §7 错误码：0 成功 / 20 非 READY / 21 执行中重复触发 */
void keyseq_cancel(void);
bool keyseq_is_busy(void);
int  keyseq_send_ascii(const char *s, size_t n);  /* 返回按键上报失败次数；clear_clip / 模式 B / 裸串逐键发 */
#endif

#endif /* KF_KEYSEQ_H */
