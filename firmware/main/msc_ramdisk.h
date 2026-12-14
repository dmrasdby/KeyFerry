#ifndef KF_MSC_RAMDISK_H
#define KF_MSC_RAMDISK_H

#include <stdint.h>
#include <stddef.h>

/* 8KB 片内 SRAM FAT12 镜像，卷标 KEYFERRY，根文件 KF.txt。
 * 只读：主机 SCSI WRITE 一律拒绝；内容由固件 msc_ramdisk_write_kf_txt 更新。 */

void msc_ramdisk_init(void);
int  msc_ramdisk_write_kf_txt(const uint8_t *data, size_t n);

#endif
