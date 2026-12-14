#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""USB 烧录（远程进下载模式，不用按 BOOT+RST）。

背景：固件跑起来后占用 USB PHY，USB-Serial-JTAG 的 COM 口消失。
固件的 {"c":"bootloader"} 命令会写 RTC_CNTL_FORCE_DOWNLOAD_BOOT 后重启，
ROM 看到标志直接进下载模式，COM 口重新出现。

⚠️ 这条路只在设备**当前固件**已包含 bootloader 命令时可用。
   进入的下载模式枚举成 VID_303A&PID_0009，其 JTAG 接口在 Windows 上
   缺驱动（Code 28），串口时好时坏 —— 所以本脚本对端口做多次重试。
   若一直失败，改用 BLE OTA（tools/kf_ota.py）或手动 BOOT+RST。

关键细节：
  - 必须用 --after watchdog-reset：USB-JTAG 上 hard-reset 会拉 DTR（实为 GPIO0）
    导致复位后又回下载模式
  - 烧完不要单独跑 write-mem 清标志：那会断开端口。
    新固件的 app_main 会调 kf_bootloader_clear_pending() 自己清
   - PowerShell 里 $arr[0] 对单元素字符串会取到第一个字符，本脚本用 Python 规避该行为

用法：
  python kf_flash_usb.py                 # 全自动
  python kf_flash_usb.py --port COM4     # 设备已在下载模式
"""

import argparse
import asyncio
import json
import subprocess
import sys
import time
from pathlib import Path

BASE = "4B464552-{:04x}-1000-8000-00805F9B34FB"
CMD = BASE.format(0x0003)

PY313 = sys.executable  # 用当前解释器，便于在不同环境运行
BUILD = Path(__file__).resolve().parent.parent / "build"

IMAGES = [
    ("bootloader/bootloader.bin", 0x0),
    ("partition_table/partition-table.bin", 0x8000),
    ("ota_data_initial.bin", 0xF000),
    ("keyferry.bin", 0x20000),
]


def list_ports():
    from serial.tools import list_ports as lp
    return [p.device for p in lp.comports()]


def port_ready(port, timeout=30.0):
    """等端口真能打开。下载模式刚枚举时 Windows 会报 PermissionError 13。"""
    import serial
    end = time.time() + timeout
    while time.time() < end:
        try:
            sp = serial.Serial(port, 115200, timeout=0.2)
            sp.close()
            return True
        except Exception:
            time.sleep(0.5)
    return False


async def send_bootloader(timeout=15.0):
    from bleak import BleakClient, BleakScanner
    print("扫描 KeyFerry ...")
    dev = await BleakScanner.find_device_by_filter(
        lambda d, ad: d.name and "KeyFerry" in d.name, timeout=timeout)
    if dev is None:
        print("  未找到设备（可能已在下载模式，或 BLE 已停）")
        return False
    print(f"  找到 {dev.name}，发送 bootloader 命令")
    try:
        async with BleakClient(dev, timeout=15.0) as cli:
            await cli.write_gatt_char(CMD, b'{"c":"bootloader"}', response=True)
            print("  命令已发出，设备正在重启")
    except Exception as e:
        print(f"  连接中断（预期，设备正在重启）：{type(e).__name__}")
    return True


def flash(port):
    missing = [n for n, _ in IMAGES if not (BUILD / n).exists()]
    if missing:
        print(f"缺少构建产物：{missing}\n先跑 idf.py build")
        return 2
    cmd = [PY313, "-m", "esptool", "--chip", "esp32s3", "-p", port, "-b", "460800",
           "--before", "no-reset", "--after", "watchdog-reset",
           "write-flash", "--flash-mode", "dio", "--flash-freq", "80m",
           "--flash-size", "16MB"]
    for name, off in IMAGES:
        cmd += [hex(off), str(BUILD / name)]
    print(f"烧录到 {port} ...")
    return subprocess.run(cmd).returncode


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--port", help="设备已在下载模式时直接指定")
    ap.add_argument("--no-ble", action="store_true", help="跳过 BLE 进下载模式")
    args = ap.parse_args()

    before = set(list_ports())
    print(f"当前串口：{sorted(before) or '（无）'}")

    port = args.port
    if not port:
        if not args.no_ble:
            asyncio.run(send_bootloader())
            print("等待下载模式串口出现 ...")
            end = time.time() + 30
            while time.time() < end:
                cands = [p for p in list_ports() if p not in before]
                if cands:
                    port = cands[0]
                    print(f"  发现 {port}")
                    break
                time.sleep(0.6)
        if not port:
            cands = [p for p in list_ports() if p != "COM1"]
            if len(cands) == 1:
                port = cands[0]
                print(f"兜底使用 {port}")

    if not port:
        print("\n没找到可烧录的串口。")
        print("备选：1) 手动按 BOOT+RST 后重跑 --no-ble")
        print("      2) 改用 BLE OTA：python tools/kf_ota.py")
        return 1

    print(f"等 {port} 就绪 ...")
    if not port_ready(port):
        print(f"{port} 一直打不开（下载模式的 JTAG 接口缺驱动时会这样）。")
        print("备选：改用 BLE OTA：python tools/kf_ota.py")
        return 1

    rc = flash(port)
    if rc == 0:
        print("\n烧录完成。设备已通过看门狗复位启动新固件。")
        print("新固件的 app_main 会自动清掉 RTC 下载标志，下次复位正常。")
    else:
        print(f"\n烧录失败，退出码 {rc}")
        print("末尾的「Cannot configure port」通常是 watchdog-reset 断开重枚举，属正常。")
    return rc


if __name__ == "__main__":
    sys.exit(main())
