/* 片内 SRAM FAT12 镜像，卷标 KEYFERRY。根目录三个只读文件：
 *   KF.txt          —— 最近一次送入的文本（U盘模式给 kf_watch 粘贴用）
 *   KFWATCH.BAT     —— U盘监听脚本启动器（引用 KFWATCH.PS1）
 *   KFWATCH.PS1     —— U盘监听脚本（原始扇区读 KF.txt → 剪贴板 → Ctrl+V）
 * 把 PC 脚本随盘带出，允许U盘的机器可直接拷出使用。
 *
 * 🔴 为什么没用 esp_tinyusb 的 storage 封装：它只支持 SPI Flash / SD MMC 媒介，
 *    而契约要求内容在片内 SRAM（掉电即失、不留明文、不磨损 flash）。
 *    因此自己用 TinyUSB 原生 tud_msc_*_cb 回调提供块读写，write10 直接拒绝（只读）。
 *
 * 几何（56KB = 112 × 512B，1 扇区/簇）：LBA0 引导；LBA1–2 FAT12；LBA3–4 根目录；LBA5.. 数据。
 * 数据区按簇号连续映射：cluster c → LBA(5 + c-2)。
 * 布局（各文件固定不互相覆盖）：
 *   KF.txt        簇 2 起，最多 34 簇（17408B）
 *   KFWATCH.BAT   簇 40（1 簇）
 *   KFWATCH.PS1   簇 41 起（按长度占若干簇，示例 6 簇）
 */

#include "msc_ramdisk.h"
#include "protocol.h"
#include "event_codes.h"
#include "logbuf.h"
#include "msc_script_files.h"
#include <string.h>
#include <stdlib.h>

#define KF_BLK          KF_MSC_BLOCK_SIZE
#define KF_TOTAL_BLOCKS (KF_RAMDISK_SIZE / KF_MSC_BLOCK_SIZE)  /* 112 */
#define KF_RSVD_BLOCKS  1
#define KF_FAT_BLOCKS   2
#define KF_ROOT_BLOCKS  2
#define KF_ROOT_ENTRIES 32

#define KF_LBA_BOOT     (0)
#define KF_LBA_FAT      (KF_LBA_BOOT + KF_RSVD_BLOCKS)   /* 1 */
#define KF_LBA_ROOT     (KF_LBA_FAT + KF_FAT_BLOCKS)     /* 3 */
#define KF_LBA_DATA     (KF_LBA_ROOT + KF_ROOT_BLOCKS)   /* 5 */

#define KF_FILE_CLUSTER 2
#define KF_TXT_MAX_CL   34
#define KF_BAT_CLUSTER  40
#define KF_PS1_CLUSTER  41
#define KF_FILE_CAP     (KF_TXT_MAX_CL * KF_BLK)         /* 17408 */

#define KF_CLUSTER_LBA(c) (KF_LBA_DATA + ((c) - KF_FILE_CLUSTER))

#define FAT12_FREE      0x000
#define FAT12_EOC       0xFFF

/* RAM 盘仅 U 模式分配（省内部 RAM 给 WiFi）。 */
static uint8_t *s_disk;
static uint32_t s_file_size;

static void put16(uint8_t *p, uint16_t v) { p[0] = (uint8_t)v; p[1] = (uint8_t)(v >> 8); }
static void put32(uint8_t *p, uint32_t v)
{
    p[0] = (uint8_t)v; p[1] = (uint8_t)(v >> 8);
    p[2] = (uint8_t)(v >> 16); p[3] = (uint8_t)(v >> 24);
}

static void fat12_set(uint8_t *fat, uint16_t n, uint16_t val)
{
    uint32_t off = (uint32_t)n + (n >> 1);
    if (n & 1) {
        fat[off]     = (uint8_t)((fat[off] & 0x0F) | ((val & 0x0F) << 4));
        fat[off + 1] = (uint8_t)(val >> 4);
    } else {
        fat[off]     = (uint8_t)(val & 0xFF);
        fat[off + 1] = (uint8_t)((fat[off + 1] & 0xF0) | ((val >> 8) & 0x0F));
    }
}

static void build_boot(void)
{
    uint8_t *b = s_disk + KF_LBA_BOOT * KF_BLK;
    memset(b, 0, KF_BLK);
    b[0] = 0xEB; b[1] = 0x3C; b[2] = 0x90;
    memcpy(b + 3, "MSDOS5.0", 8);
    put16(b + 11, KF_BLK);
    b[13] = 1;
    put16(b + 14, KF_RSVD_BLOCKS);
    b[16] = 1;
    put16(b + 17, KF_ROOT_ENTRIES);
    put16(b + 19, KF_TOTAL_BLOCKS);
    b[21] = 0xF8;
    put16(b + 22, KF_FAT_BLOCKS);
    put16(b + 24, 1);
    put16(b + 26, 1);
    put32(b + 28, 0);
    put32(b + 32, 0);
    b[36] = 0x80; b[37] = 0x00; b[38] = 0x29;
    put32(b + 39, 0x4B465946u);
    memcpy(b + 43, "KEYFERRY   ", 11);
    memcpy(b + 54, "FAT12   ", 8);
    b[510] = 0x55; b[511] = 0xAA;
}

static void build_fat(void)
{
    uint8_t *f = s_disk + KF_LBA_FAT * KF_BLK;
    memset(f, 0, KF_FAT_BLOCKS * KF_BLK);
    fat12_set(f, 0, (uint16_t)(0xF00 | 0xF8));
    fat12_set(f, 1, FAT12_EOC);
}

static void set_chain(uint8_t *fat, uint16_t start, uint32_t clusters)
{
    if (clusters == 0) { return; }
    for (uint32_t i = 0; i < clusters; i++) {
        uint16_t c = (uint16_t)(start + i);
        uint16_t next = (i + 1 < clusters) ? (uint16_t)(c + 1) : FAT12_EOC;
        fat12_set(fat, c, next);
    }
}

static uint32_t clusters_of(unsigned len) { return (len + KF_BLK - 1) / KF_BLK; }

/** 写一个目录项（8.3 名 11 字节）。size=0 时首簇按 FAT 规范置 0。 */
static void put_entry(uint8_t *e, const char *name11, uint8_t attr,
                      uint16_t start, uint32_t size)
{
    memcpy(e, name11, 11);
    e[11] = attr;               /* 0x01 只读 */
    put16(e + 26, size ? start : 0);
    put32(e + 28, size);
}

static void rebuild_root_and_chain(uint32_t kf_size)
{
    uint8_t *fat = s_disk + KF_LBA_FAT * KF_BLK;
    build_fat();

    uint32_t kc = clusters_of(kf_size);
    if (kc > KF_TXT_MAX_CL) { kc = KF_TXT_MAX_CL; }
    if (kc == 0) { kc = 0; }
    set_chain(fat, KF_FILE_CLUSTER, kc);
    set_chain(fat, KF_BAT_CLUSTER, clusters_of(KF_WATCH_BAT_LEN));
    set_chain(fat, KF_PS1_CLUSTER, clusters_of(KF_WATCH_PS1_LEN));

    uint8_t *root = s_disk + KF_LBA_ROOT * KF_BLK;
    memset(root, 0, KF_ROOT_BLOCKS * KF_BLK);
    memcpy(root + 0, "KEYFERRY   ", 11);
    root[11] = 0x08;
    put_entry(root + 32, "KF      TXT", 0x01, KF_FILE_CLUSTER, kf_size);
    put_entry(root + 64, "KFU     BAT", 0x01, KF_BAT_CLUSTER, KF_WATCH_BAT_LEN);
    put_entry(root + 96, "KFU     PS1", 0x01, KF_PS1_CLUSTER, KF_WATCH_PS1_LEN);
}

void msc_ramdisk_init(void)
{
    if (!s_disk) {
        s_disk = (uint8_t *)malloc(KF_RAMDISK_SIZE);
        if (!s_disk) { return; }
    }
    memset(s_disk, 0, KF_RAMDISK_SIZE);
    build_boot();

    /* 写入两个脚本文件的数据（固定区，KF.txt 不会覆盖它们） */
    memcpy(s_disk + KF_CLUSTER_LBA(KF_BAT_CLUSTER) * KF_BLK, KF_WATCH_BAT, KF_WATCH_BAT_LEN);
    memcpy(s_disk + KF_CLUSTER_LBA(KF_PS1_CLUSTER) * KF_BLK, KF_WATCH_PS1, KF_WATCH_PS1_LEN);

    s_file_size = 0;
    rebuild_root_and_chain(0);
}

int msc_ramdisk_write_kf_txt(const uint8_t *data, size_t n)
{
    if (!s_disk) { return 0; }
    if (!data || n > KF_FILE_CAP) {
        logbuf_append(KF_LV_E, KF_EVT_DISK_WRITE_FAIL, KF_LINK_FW, 0, (uint32_t)n, 0,
                      KF_ERR_DISK_WRITE, 0);
        return -1;
    }
    uint8_t *dst = s_disk + KF_LBA_DATA * KF_BLK;
    memset(dst, 0, KF_TXT_MAX_CL * KF_BLK);   /* 只清 KF.txt 区，别碰脚本区 */
    memcpy(dst, data, n);
    s_file_size = (uint32_t)n;
    rebuild_root_and_chain(s_file_size);
    return 0;
}

#ifndef KEYFERRY_HOST_TEST
#include "tusb.h"

int32_t tud_msc_write10_cb(uint8_t lun, uint32_t lba, uint32_t offset,
                           uint8_t *buffer, uint32_t bufsize)
{
    (void)lun; (void)lba; (void)offset; (void)buffer; (void)bufsize;
    return -1;
}

int32_t tud_msc_read10_cb(uint8_t lun, uint32_t lba, uint32_t offset,
                          void *buffer, uint32_t bufsize)
{
    (void)lun;
    if (!s_disk) { return -1; }
    if (lba >= KF_TOTAL_BLOCKS || offset >= KF_BLK) { return -1; }
    uint32_t n = bufsize;
    if (offset + n > KF_BLK) { n = KF_BLK - offset; }
    memcpy(buffer, s_disk + lba * KF_BLK + offset, n);
    return (int32_t)n;
}

void tud_msc_capacity_cb(uint8_t lun, uint32_t *block_count, uint16_t *block_size)
{
    (void)lun;
    *block_count = KF_TOTAL_BLOCKS;
    *block_size  = (uint16_t)KF_BLK;
}

bool tud_msc_is_writable_cb(uint8_t lun) { (void)lun; return false; }
uint8_t tud_msc_get_maxlun_cb(void) { return 1; }
bool tud_msc_test_unit_ready_cb(uint8_t lun) { (void)lun; return true; }

void tud_msc_inquiry_cb(uint8_t lun, uint8_t vendor_id[8], uint8_t product_id[16],
                        uint8_t product_rev[4])
{
    (void)lun;
    memset(vendor_id, ' ', 8);
    memset(product_id, ' ', 16);
    memset(product_rev, ' ', 4);
    memcpy(vendor_id,  "KEYFERRY", 8);
    memcpy(product_id, "KF RAMDISK", 10);
    memcpy(product_rev, "1.4", 3);
}

bool tud_msc_start_stop_cb(uint8_t lun, uint8_t power_condition, bool start, bool load_eject)
{
    (void)lun; (void)power_condition; (void)start; (void)load_eject;
    return true;
}
#endif
