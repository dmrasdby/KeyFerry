/* 常用文本存 macro 分区：每条固定 512B 槽位，槽首 2 字节为长度，其余是正文。
 * 用 esp_partition_* 裸读写而不是挂文件系统：只有定长槽位、无需目录项，
 * 也避免与主机同时访问同一介质（tusb_msc 明确不允许）。 */

#include "macro.h"
#include "protocol.h"
#include "event_codes.h"
#include "logbuf.h"
#include <string.h>

#ifndef KEYFERRY_HOST_TEST
#include "esp_partition.h"
static const esp_partition_t *s_part;
#endif

static uint8_t s_ram[KF_MACRO_MAX_COUNT][KF_MACRO_SLOT_SIZE];
static uint16_t s_len[KF_MACRO_MAX_COUNT];

void macro_init(void)
{
#ifndef KEYFERRY_HOST_TEST
    s_part = esp_partition_find_first(ESP_PARTITION_TYPE_DATA,
                                      ESP_PARTITION_SUBTYPE_DATA_SPIFFS,
                                      KF_MACRO_PART_NAME);
    if (!s_part) { return; }
    /* 整分区一次读入 RAM，之后写回按槽位擦写；分区 1MB 远大于 32×512B */
    esp_partition_read(s_part, 0, s_ram, sizeof(s_ram));
#endif
    for (int i = 0; i < KF_MACRO_MAX_COUNT; i++) {
        uint16_t n = (uint16_t)s_ram[i][0] | ((uint16_t)s_ram[i][1] << 8);
        s_len[i] = (n <= KF_MACRO_TEXT_MAX) ? n : 0;
    }
}

static int flush_slot(uint8_t id)
{
#ifndef KEYFERRY_HOST_TEST
    if (!s_part) { return -1; }
    size_t off = (size_t)id * KF_MACRO_SLOT_SIZE;
    /* 分区按 4KB 扇区擦除，槽位只有 512B：读整扇区→改→擦→写回。
     * 🔴 扇区缓冲必须是 static：本函数在 NimBLE host 写回调（栈仅 4KB）里调用，
     *    4096 字节栈数组必然爆栈（2026-12-08 审查）。写操作在 GATT 回调中串行发生。 */
    static uint8_t sector[4096];
    size_t base = off & ~((size_t)4095);
    if (esp_partition_read(s_part, base, sector, sizeof(sector)) != ESP_OK) { return -1; }
    memcpy(sector + (off - base), s_ram[id], KF_MACRO_SLOT_SIZE);
    if (esp_partition_erase_range(s_part, base, sizeof(sector)) != ESP_OK) { return -1; }
    return esp_partition_write(s_part, base, sector, sizeof(sector)) == ESP_OK ? 0 : -1;
#else
    (void)id;
    return 0;
#endif
}

int macro_put(uint8_t id, const char *title, const uint8_t *bytes, size_t n)
{
    (void)title;  /* 标题只在 App 显示，设备侧不存、不记日志 */
    if (id >= KF_MACRO_MAX_COUNT || n > KF_MACRO_TEXT_MAX || !bytes) { return -1; }
    memset(s_ram[id], 0, KF_MACRO_SLOT_SIZE);
    s_ram[id][0] = (uint8_t)(n & 0xFF);
    s_ram[id][1] = (uint8_t)(n >> 8);
    memcpy(s_ram[id] + 2, bytes, n);
    s_len[id] = (uint16_t)n;
    int rc = flush_slot(id);
    logbuf_append(rc == 0 ? KF_LV_I : KF_LV_E,
                  KF_EVT_MACRO_SYNC, KF_LINK_FW, (uint32_t)id, (uint32_t)n, 0, rc, 0);
    return rc;
}

int macro_del(uint8_t id)
{
    if (id >= KF_MACRO_MAX_COUNT) { return -1; }
    memset(s_ram[id], 0, KF_MACRO_SLOT_SIZE);
    s_len[id] = 0;
    return flush_slot(id);
}

int macro_clear(void)
{
    memset(s_ram, 0, sizeof(s_ram));
    memset(s_len, 0, sizeof(s_len));
#ifndef KEYFERRY_HOST_TEST
    if (s_part) { esp_partition_erase_range(s_part, 0, sizeof(s_ram)); }
#endif
    return 0;
}
