/* NVS 设置封装：字符串与 u32 共用同一命名空间，bool 存成 0/1 的 u32。
 * 🔴 wifi_pass / token 在固件里只是普通键值，读取后直接交给 WiFi/HTTP 模块，
 *    绝不传给 logbuf_append，也绝不打印到串口日志。 */

#include "cfg.h"
#include "protocol.h"

#ifndef KEYFERRY_HOST_TEST
#include "nvs.h"
#include "nvs_flash.h"
#include <string.h>
#include <stdio.h>
#include <stdlib.h>   /* malloc / free：cfg_get_str 的超长截断路径用 */

#define KF_NVS_NS "keyferry"
static nvs_handle_t s_ns;
static bool s_open;

/* 档位编号迁移（2026-12-11 两次重排）。

 * 🔴 为什么必须做：
 *   档位编号改过两次，老配置里存的值在新固件里含义不同。
 *   不做迁移的话会出现**静默失效**：用户只看到「设备坏了」。
 *
 *   第一次重排（v0.9.17）：P3 空位填上，旧 P4(热键)→P3、旧 P5(UART)→P4
 *   第二次重排（删除 UART）：旧 P4(UART)→P3、旧 P5(纯键盘)→P4
 *
 * 当前映射（schema 1 → 2）：
 *   P1 → P1（不变）
 *   P2 → P2（不变）
 *   P3 → P3（不变）
 *   P4 → P3（UART 已删除，回落到最接近的可用档）
 *   P5 → P4（纯键盘前移补位）
 *
 * 🔴 为什么删除 UART：
 *   它要求电脑上装助手，而禁用 U 盘的环境基本也会禁装第三方软件 ——
 *   前提自相矛盾，在它声称的场景里根本走不通。
 *
 * 🔴 用 schema 标记保证只迁移一次：
 *   迁移后写 KF_CFG_SCHEMA=2。不这样做的话，
 *   用户在新固件里主动选了 P4（纯键盘），重启后会被再次迁移成 P3。
 */
#define KF_CFG_SCHEMA        "cfg_schema"
#define KF_SCHEMA_CURRENT    2u

static void cfg_migrate_profile(void)
{
    if (!s_open) { return; }

    uint32_t schema = 0;
    if (nvs_get_u32(s_ns, KF_CFG_SCHEMA, &schema) == ESP_OK &&
        schema >= KF_SCHEMA_CURRENT) {
        return;   /* 已迁移过 */
    }

    char prof[8];
    size_t need = sizeof(prof);
    if (nvs_get_str(s_ns, KF_CFG_PROFILE, prof, &need) == ESP_OK) {
        const char *to = NULL;
        if (strcmp(prof, "P4") == 0)      { to = "P3"; }
        else if (strcmp(prof, "P5") == 0) { to = "P4"; }
        if (to) {
            nvs_set_str(s_ns, KF_CFG_PROFILE, to);
        }
    }

    /* 键序模板也要跟着迁：旧 P4 的模板是热键模板，
     * 迁到 P3 后模板内容不变（都是 Ctrl+Alt+Shift+F12|W800|Ctrl+V），
     * 所以不需要动。但旧 P5 是空模板，迁到 P4 后也是空模板，同样不用动。
     *
     * ⇒ 模板不需要迁移，只有档位名需要。 */

    nvs_set_u32(s_ns, KF_CFG_SCHEMA, KF_SCHEMA_CURRENT);
    nvs_commit(s_ns);
}

void cfg_init(void)
{
    esp_err_t err = nvs_flash_init();
    if (err == ESP_ERR_NVS_NO_FREE_PAGES || err == ESP_ERR_NVS_NEW_VERSION_FOUND) {
        nvs_flash_erase();
        nvs_flash_init();
    }
    s_open = (nvs_open(KF_NVS_NS, NVS_READWRITE, &s_ns) == ESP_OK);
    cfg_migrate_profile();
}

uint32_t cfg_get_u32(const char *key, uint32_t def)
{
    uint32_t v = def;
    if (s_open) { nvs_get_u32(s_ns, key, &v); }
    return v;
}

int cfg_get_str(const char *key, char *out, size_t cap, const char *def)
{
    if (!out || cap == 0) { return -1; }
    out[0] = '\0';
    if (!s_open) {
        if (def) { snprintf(out, cap, "%s", def); }
        return 0;
    }
    /* 先探测实际长度，再决定怎么读。
     *
     * 🔴 这里有个反直觉的坑（2026-12-10 修）：
     *    nvs_get_str() 在 *length < 实际长度时**不会截断**，
     *    而是返回 ESP_ERR_NVS_INVALID_LENGTH 并把值整个丢弃。
     *    所以原写法 `n = min(need, cap); nvs_get_str(..., &n)` 在超长时
     *    必然失败 → 静默回退默认值，注释声称的「按 cap-1 截断」根本没发生。
     *    后果：用户存了 300 字节的模板，读的时候静默变回默认模板，
     *    而 App 侧看到「设置写成功」，极难排查。
     *
     * 正确做法：超长时先读进临时堆缓冲，再 strncpy 截断。
     * 返回值：0 = 正常/用了默认值，1 = 被截断（调用方可据此提示）。 */
    size_t need = 0;
    if (nvs_get_str(s_ns, key, NULL, &need) != ESP_OK || need == 0) {
        if (def) { snprintf(out, cap, "%s", def); }
        return 0;
    }
    if (need < cap) {
        size_t n = need;
        if (nvs_get_str(s_ns, key, out, &n) != ESP_OK) {
            if (def) { snprintf(out, cap, "%s", def); }
            return 0;
        }
        return 0;
    }
    /* 超长：读进临时缓冲再截断。这个路径很少走（配置值本来就该在上限内），
     * 用 malloc 而不是栈数组，避免又踩 httpd 任务 4096 字节栈的坑。 */
    char *tmp = (char *)malloc(need);
    if (!tmp) {
        if (def) { snprintf(out, cap, "%s", def); }
        return 0;
    }
    size_t n = need;
    int rc = nvs_get_str(s_ns, key, tmp, &n);
    if (rc == ESP_OK) {
        snprintf(out, cap, "%s", tmp);   /* snprintf 保证 NUL 结尾且不越界 */
    } else if (def) {
        snprintf(out, cap, "%s", def);
    }
    free(tmp);
    return (rc == ESP_OK) ? 1 : 0;
}

int cfg_set_u32(const char *key, uint32_t v)
{
    if (!s_open) { return -1; }
    if (nvs_set_u32(s_ns, key, v) != ESP_OK) { return -1; }
    /* 🔴 必须 commit：不提交时值只留在 NVS 缓存里，掉电或重启就丢，
     *    表现为「设置写成功、STATUS 也变了，但重新上电又回默认」。 */
    return nvs_commit(s_ns) == ESP_OK ? 0 : -1;
}

int cfg_set_bool(const char *key, bool v) { return cfg_set_u32(key, v ? 1u : 0u); }

int cfg_set_str(const char *key, const char *v)
{
    if (!s_open) { return -1; }
    if (nvs_set_str(s_ns, key, v ? v : "") != ESP_OK) { return -1; }
    return nvs_commit(s_ns) == ESP_OK ? 0 : -1;
}

#else  /* KEYFERRY_HOST_TEST：纯逻辑单测不需要 NVS */

#include <string.h>
#include <stdio.h>
void cfg_init(void) {}
uint32_t cfg_get_u32(const char *key, uint32_t def) { (void)key; return def; }
int cfg_get_str(const char *key, char *out, size_t cap, const char *def)
{
    (void)key;
    if (!out || cap == 0) { return -1; }
    snprintf(out, cap, "%s", def ? def : "");
    return 0;
}
int cfg_set_u32(const char *key, uint32_t v) { (void)key; (void)v; return 0; }
int cfg_set_bool(const char *key, bool v) { (void)key; (void)v; return 0; }
int cfg_set_str(const char *key, const char *v) { (void)key; (void)v; return 0; }
#endif
