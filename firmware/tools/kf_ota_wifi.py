#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""WiFi 烧录 KeyFerry 固件 —— 比 BLE OTA 快两个数量级（BLE OTA 约 2 KB/s）。

工作方式：
   1. 通过 BLE 发 {"c":"ota_ap"}，设备停 BLE、开热点（SSID 见 AP_SSID 示例）
  2. PC 连上该热点（设备 IP 固定 192.168.4.1）
  3. HTTP POST /api/ota 上传原始 .bin（不分片、不带帧头）
  4. 设备写 OTA 分区 → 自动重启进新固件

为什么不用 USB：固件占用 USB PHY，跑起来后 COM 口消失，必须手动按 BOOT+RST。

用法：
  python kf_ota_wifi.py                # 全自动：发命令 → 连热点 → 上传 → 恢复原网络
  python kf_ota_wifi.py --no-ble       # 设备热点已开着，只做上传
  python kf_ota_wifi.py --keep-wifi    # 上传完不切回原 WiFi
"""

import argparse
import asyncio
import json
import os
import subprocess
import sys
import time
import urllib.request
from pathlib import Path

BASE = "4B464552-{:04x}-1000-8000-00805F9B34FB"
CMD = BASE.format(0x0003)

BUILD = Path(__file__).resolve().parent.parent / "build"

# 示例热点名；密码不写死，从环境变量 KF_OTA_AP_PASS 或 --ap-pass 读取，默认空。
AP_SSID = "EXAMPLE-OTA-AP"
AP_PASS = os.environ.get("KF_OTA_AP_PASS", "")
AP_IP = "192.168.4.1"


def run(cmd, **kw):
    """跑命令并返回 (rc, stdout+stderr)。Windows 下统一用 UTF-8 解码。"""
    r = subprocess.run(cmd, capture_output=True, text=True,
                       encoding="utf-8", errors="replace", **kw)
    return r.returncode, (r.stdout or "") + (r.stderr or "")


def current_wifi_profile():
    """返回当前连着的 WiFi 名（用来上传后恢复）。"""
    rc, out = run(["netsh", "wlan", "show", "interfaces"])
    if rc != 0:
        return None
    for line in out.splitlines():
        if "SSID" in line and "BSSID" not in line:
            parts = line.split(":", 1)
            if len(parts) == 2:
                name = parts[1].strip()
                if name:
                    return name
    return None


def connect_wifi(ssid, password=None):
    """连指定 SSID。设备热点不在已保存配置里，所以要现建一个 profile。"""
    rc, out = run(["netsh", "wlan", "connect", f"name={ssid}"])
    if rc == 0 and "completed" in out.lower():
        return True
    if password is None:
        return False
    # 新建临时 profile
    xml = f"""<?xml version="1.0"?>
<WLANProfile xmlns="http://www.microsoft.com/networking/WLAN/profile/v1">
  <name>{ssid}</name>
  <SSIDConfig><SSID><name>{ssid}</name></SSID></SSIDConfig>
  <connectionType>ESS</connectionType>
  <connectionMode>manual</connectionMode>
  <MSM><security>
    <authEncryption>
      <authentication>WPA2PSK</authentication>
      <encryption>AES</encryption>
      <useOneX>false</useOneX>
    </authEncryption>
    <sharedKey>
      <keyType>passPhrase</keyType>
      <protected>false</protected>
      <keyMaterial>{password}</keyMaterial>
    </sharedKey>
  </security></MSM>
</WLANProfile>"""
    tmp = Path.cwd() / "_kf_ap_profile.xml"
    tmp.write_text(xml, encoding="utf-8")
    try:
        run(["netsh", "wlan", "add", "profile", f"filename={tmp}", "user=current"])
        rc, out = run(["netsh", "wlan", "connect", f"name={ssid}"])
        return rc == 0
    finally:
        try:
            tmp.unlink()
        except OSError:
            pass


def wait_http(timeout=25.0):
    """等设备的 HTTP 服务起来（热点刚开会有一小段不可达）。"""
    end = time.time() + timeout
    while time.time() < end:
        try:
            with urllib.request.urlopen(f"http://{AP_IP}/", timeout=2) as r:
                if r.status == 200:
                    return True
        except Exception:
            pass
        time.sleep(0.8)
    return False


def upload(fw: Path):
    data = fw.read_bytes()
    print(f"上传 {fw.name}：{len(data)} 字节 → http://{AP_IP}/api/ota")
    req = urllib.request.Request(
        f"http://{AP_IP}/api/ota", data=data, method="POST",
        headers={"Content-Type": "application/octet-stream",
                 "Content-Length": str(len(data))})
    t0 = time.time()
    try:
        with urllib.request.urlopen(req, timeout=180) as r:
            body = r.read().decode("utf-8", errors="replace")
            dt = time.time() - t0
            print(f"HTTP {r.status}：{body}")
            print(f"用时 {dt:.1f}s（{len(data)/dt/1024:.0f} KB/s）")
            return 0 if r.status == 200 else 1
    except Exception as e:
        # 设备提交完就重启，连接被断开是正常的
        dt = time.time() - t0
        print(f"连接中断（{type(e).__name__}），用时 {dt:.1f}s")
        print("若设备随后重启，说明固件已写入成功。")
        return 0


async def request_ota_ap(timeout=15.0):
    from bleak import BleakClient, BleakScanner
    print("扫描 KeyFerry ...")
    dev = await BleakScanner.find_device_by_filter(
        lambda d, ad: d.name and "KeyFerry" in d.name, timeout=timeout)
    if dev is None:
        print("未找到 KeyFerry")
        return False
    print(f"找到 {dev.name}，发送 ota_ap 命令")
    try:
        async with BleakClient(dev, timeout=15.0) as cli:
            await cli.write_gatt_char(CMD, b'{"c":"ota_ap"}', response=True)
            print("命令已发出，设备将关闭 BLE 并开热点")
    except Exception as e:
        print(f"连接中断（预期，设备正在切换）：{type(e).__name__}")
    return True


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("firmware", nargs="?", help="固件路径，默认 build/keyferry.bin")
    ap.add_argument("--no-ble", action="store_true", help="跳过 BLE 开热点这步")
    ap.add_argument("--keep-wifi", action="store_true", help="上传完不切回原 WiFi")
    ap.add_argument("--ap-pass", help="设备热点密码，默认取环境变量 KF_OTA_AP_PASS（空表示开放热点）")
    args = ap.parse_args()

    fw = Path(args.firmware) if args.firmware else BUILD / "keyferry.bin"
    if not fw.exists():
        print(f"找不到固件：{fw}\n先跑 idf.py build")
        return 2

    original = current_wifi_profile()
    print(f"当前 WiFi：{original or '（无）'}")

    if not args.no_ble:
        if not asyncio.run(request_ota_ap()):
            return 1
        print("等设备热点出现（约 3-5 秒）...")
        time.sleep(4)

    print(f"连接热点 {AP_SSID} ...")
    ap_pass = args.ap_pass if args.ap_pass is not None else AP_PASS
    if not connect_wifi(AP_SSID, ap_pass or None):
        print(f"连不上 {AP_SSID}。请检查 KF_OTA_AP_PASS / --ap-pass，或手动连一次后重跑 --no-ble")
        return 1

    if not wait_http():
        print(f"设备 HTTP 服务没响应（{AP_IP}）。确认热点已连上。")
        return 1
    print("设备 HTTP 服务就绪")

    rc = upload(fw)

    if not args.keep_wifi and original and original != AP_SSID:
        print(f"切回原 WiFi：{original}")
        connect_wifi(original)

    print("\nWiFi 烧录完成。设备应已重启进新固件。")
    return rc


if __name__ == "__main__":
    sys.exit(main())
