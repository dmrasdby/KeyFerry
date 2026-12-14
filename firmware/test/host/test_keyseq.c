/* 键序模板展开单测：W<n>、组合键、档位占位符、ASCII→HID。纯 C，不依赖 ESP-IDF。 */
#include "keyseq.h"
#include "protocol.h"
#include <assert.h>
#include <stdio.h>
#include <string.h>

int main(void)
{
    uint16_t ms = 0;
    assert(kf_parse_wait("W1200", &ms) && ms == 1200);
    assert(!kf_parse_wait("Wx", &ms));

    uint8_t mod = 0, kc = 0;
    assert(kf_parse_combo("Ctrl+A", &mod, &kc) && mod == KF_MOD_LCTRL && kc == 0x04);
    assert(kf_parse_combo("Win+R", &mod, &kc) && mod == KF_MOD_LGUI && kc == 0x15);
    assert(kf_parse_combo("Enter", &mod, &kc) && kc == KF_HID_ENTER);

    /* 三种命令档位（CMD安装/CMD盘符/Helper）已删除：任何档位都返回空串 */
    assert(strcmp(kf_profile_cmd("P1"), "") == 0);
    assert(strcmp(kf_profile_cmd("P4"), "") == 0);

    uint8_t m = 0;
    assert(kf_ascii_to_hid('a', &m) == 0x04);
    assert(kf_ascii_to_hid('A', &m) == 0x04 && (m & KF_MOD_LSHIFT));

    kf_step_t steps[32];
    char textbuf[512];
    int n = 0;
    size_t tl = 0;
    /* 直接输入模板 "W400|{payload_direct}": 1 个 WAIT + 1 个 DIRECT 步骤，
     * host 下 {payload_direct} 用 ascii_seq 注入。 */
    assert(kf_keyseq_expand(KF_KEYSEQ_TPL_P4, "", "Hello",
                            steps, 32, textbuf, sizeof(textbuf), &n, &tl) == 0);
    assert(n == 2 && tl == 5 && strcmp(textbuf, "Hello") == 0);

    puts("test_keyseq OK");
    return 0;
}
