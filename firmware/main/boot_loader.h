#ifndef KF_BOOT_LOADER_H
#define KF_BOOT_LOADER_H

/* 主动重启进 ROM 下载模式（维护用）。
 * 用途：固件占用 USB PHY 导致 USB-Serial-JTAG 的 COM 口消失时，
 * 不用手按 BOOT+RST 也能重新烧录 —— 先发 BLE 命令 {"c":"bootloader"}，
 * 设备重启进下载模式，主机侧 COM 口随即出现。
 *
 * 调用后**不返回**（内部 esp_restart）。 */

void kf_enter_bootloader(void);

/* 启动时调用一次：如果上次是「远程进下载模式」，RTC 里的
 * FORCE_DOWNLOAD_BOOT 标志还在，必须清掉，否则每次复位都回下载模式
 * （表现为设备永远不跑应用、像变砖）。 */
void kf_bootloader_clear_pending(void);

#endif /* KF_BOOT_LOADER_H */
