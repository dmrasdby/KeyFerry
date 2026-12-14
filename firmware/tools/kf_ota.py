#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""通过 BLE OTA 升级 KeyFerry 固件 —— 不用 USB、不用按 BOOT/RST。

为什么用 OTA 而不是 USB 烧录：
本固件把内部 USB PHY 交给 TinyUSB（HID+MSC），跑起来后 USB-Serial-JTAG 的
COM 口就消失。让固件写 RTC_CNTL_FORCE_DOWNLOAD_BOOT 远程进 ROM 下载模式会
让 ROM 暴露 JTAG 接口（VID_303A&PID_0009 的 MI_02），Windows 缺驱动
（Code 28）→ 整个复合设备的串口一起打不开。远程进下载模式在该条件下不可行。

OTA 走 BLE，全程不碰 USB：
  1. CMD {"c":"ota_begin","size":<字节数>}
  2. 反复写 OTA 特征（裸字节流，按 MTU 分片）
  3. CMD {"c":"ota_commit"} → 设备切到新分区并重启
  4. 若新固件起不来，设备会自动回滚（esp_ota 的 pending-verify 机制）

只更新 app 分区，**不改分区表**（分区表变更仍需整片 USB 烧录）。

用法：
  python kf_ota.py                       # 默认上传 build/keyferry.bin
  python kf_ota.py path/to/fw.bin
"""

import asyncio
import json
import sys
import time
from pathlib import Path

BASE = "4B464552-{:04x}-1000-8000-00805F9B34FB"
CMD = BASE.format(0x0003)
STATUS = BASE.format(0x0004)
OTA = BASE.format(0x0008)

BUILD = Path(__file__).resolve().parent.parent / "build"


async def ota_update(fw_path: Path, chunk_size: int = 180):
    from bleak import BleakClient, BleakScanner

    data = fw_path.read_bytes()
    print(f"固件 {fw_path.name}：{len(data)} 字节")

    dev = await BleakScanner.find_device_by_filter(
        lambda d, ad: d.name and "KeyFerry" in d.name, timeout=15.0)
    if dev is None:
        print("未找到 KeyFerry（确认设备在广播、平板 App 已断开）")
        return 1
    print(f"连接 {dev.name} [{dev.address}]")

    async with BleakClient(dev, timeout=20.0) as cli:
        mtu = cli.mtu_size
        # 分片不超过 MTU-3，且留余量：180 在 MTU 23 和 517 下都安全
        cs = min(chunk_size, max(20, mtu - 3))
        print(f"MTU={mtu}，分片 {cs} 字节")

        # 1) 开始
        begin = json.dumps({"c": "ota_begin", "size": len(data)},
                           separators=(",", ":")).encode()
        await cli.write_gatt_char(CMD, begin, response=True)
        print("已发送 ota_begin")
        await asyncio.sleep(0.5)

        # 2) 分片写
        t0 = time.time()
        sent = 0
        last_report = 0
        for off in range(0, len(data), cs):
            chunk = data[off:off + cs]
            await cli.write_gatt_char(OTA, chunk, response=True)
            sent += len(chunk)
            pct = sent * 100 // len(data)
            if pct >= last_report + 2 or sent == len(data):
                last_report = pct
                print(f"  {pct:3d}%  {sent}/{len(data)}", end="\r", flush=True)
        dt = time.time() - t0
        print(f"\n写入完成，用时 {dt:.1f}s（{len(data)/dt/1024:.1f} KB/s）")

        # 3) 提交
        await cli.write_gatt_char(CMD, b'{"c":"ota_commit"}', response=True)
        print("已发送 ota_commit，设备将切换到新固件并重启")

    print("\n等待设备重启 ...")
    await asyncio.sleep(8)
    return 0


def main():
    if len(sys.argv) > 1:
        fw = Path(sys.argv[1])
    else:
        fw = BUILD / "keyferry.bin"
    if not fw.exists():
        print(f"找不到固件：{fw}\n先跑 idf.py build")
        return 2
    rc = asyncio.run(ota_update(fw))
    if rc == 0:
        print("OTA 完成。若设备 30 秒内没重新广播，说明新固件没起来，会自动回滚到旧版本。")
    return rc


if __name__ == "__main__":
    sys.exit(main())
