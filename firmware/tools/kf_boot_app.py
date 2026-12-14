"""把 ESP32-S3 从 ROM 下载模式切回正常启动（USB-Serial-JTAG 直连时）。

为什么需要它：本项目固件把内部 USB PHY 交给 TinyUSB（HID+MSC），跑起来后
USB-Serial-JTAG 的 COM 口消失。为了能随时烧录，固件提供了 BLE 命令
{"c":"bootloader"}，让芯片写 RTC 标志后重启进 ROM 下载模式。

但 esptool 的 `--after hard-reset` 在 USB-JTAG 端口上是**反效果**：
它拉 DTR 当 EN 用，而 USB-Serial-JTAG 的 DTR 实际连 GPIO0（BOOT），
于是复位后芯片仍然 boot:0x0 (DOWNLOAD)。

正确序列（与 esp_pylib.serial_reset.usb_jtag_bootloader_reset 的收尾相反）：
  RTS high（EN 释放）→ DTR high（GPIO0 拉高，即不按 BOOT）→ RTS 走一个
  low→high 脉冲让 EN 复位一次，DTR 保持 high。
这样芯片复位时 GPIO0 为高，ROM 正常跳转到应用分区。
"""

import sys
import time

import serial

RTC_CNTL_OPTION1 = 0x6000812C   # RTC_CNTL_FORCE_DOWNLOAD_BOOT 所在寄存器（S3）


def boot_app(port_name: str) -> None:
    """让芯片退出下载模式并正常启动应用。"""
    sp = serial.Serial(port_name, 115200, timeout=0.2)
    try:
        # 先释放两条控制线到空闲
        sp.dtr = True
        sp.rts = True
        time.sleep(0.15)

        # DTR 保持 high（GPIO0 高 = 不按 BOOT），只脉冲 RTS（EN）复位
        sp.dtr = True
        sp.rts = False          # EN 拉低，芯片进入复位
        time.sleep(0.12)
        sp.rts = True           # EN 释放，芯片启动
        time.sleep(0.4)
    finally:
        sp.close()


def clear_rtc_flag(port_name: str) -> bool:
    """用 esptool 把 RTC_CNTL_FORCE_DOWNLOAD_BOOT 清零。
    必须在下载模式下做（只有 ROM 支持 write-mem）。"""
    import subprocess
    py = sys.executable
    r = subprocess.run(
        [py, "-m", "esptool", "--chip", "esp32s3", "-p", port_name,
         "-b", "460800", "--before", "no-reset", "--after", "no-reset",
         "write-mem", hex(RTC_CNTL_OPTION1), "0x00000000"],
        capture_output=True, text=True)
    return r.returncode == 0


if __name__ == "__main__":
    port = sys.argv[1] if len(sys.argv) > 1 else "COM3"
    if clear_rtc_flag(port):
        print(f"已清除 {hex(RTC_CNTL_OPTION1)} 的 FORCE_DOWNLOAD_BOOT 标志")
    else:
        print("清除 RTC 标志失败（继续尝试复位）")
    time.sleep(0.3)
    boot_app(port)
    print(f"已向 {port} 发出正常启动复位")
