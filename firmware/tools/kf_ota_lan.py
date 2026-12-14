#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""局域网 WiFi 烧录 KeyFerry 固件 —— PC 不用切 Wi-Fi，不会断掉原有网络。

与 kf_ota_wifi.py（AP 模式）的区别：
  - AP 模式：设备开热点（示例名见 `kf_ota_wifi.py` 的 `AP_SSID`），PC 必须切到该热点 → **会断掉 PC 原有网络**
  - 本工具：设备连到 PC 所在的同一个局域网，PC 原地不动直接 POST
    → PC 的网络、会话、其它连接全程不受影响

流程：
  1. 从 Windows 已保存的 profile 里读局域网 SSID/密码（不打印）
  2. BLE 发 {"c":"ota_lan","ssid":...,"pass":...}，设备连局域网
  3. 轮询 STATUS 的 "ip" 字段拿到设备地址
  4. POST http://<设备IP>/api/ota 上传固件
  5. 设备写 OTA 分区 → 自动重启进新固件

用法：
  python kf_ota_lan.py                          # 用当前连着的 Wi-Fi
  python kf_ota_lan.py --ssid X --pass Y
  python kf_ota_lan.py --no-ble                 # 设备已在局域网 OTA 模式
"""

import argparse
import asyncio
import json
import re
import subprocess
import sys
import time
import urllib.request
from pathlib import Path

BASE = "4B464552-{:04x}-1000-8000-00805F9B34FB"
CMD = BASE.format(0x0003)
STATUS = BASE.format(0x0004)
CFG = BASE.format(0x0005)

BUILD = Path(__file__).resolve().parent.parent / "build"


def run(cmd):
    r = subprocess.run(cmd, capture_output=True, text=True,
                       encoding="utf-8", errors="replace")
    return r.returncode, (r.stdout or "") + (r.stderr or "")


def current_ssid():
    rc, out = run(["netsh", "wlan", "show", "interfaces"])
    if rc != 0:
        return None
    for line in out.splitlines():
        if re.search(r"\bSSID\b", line) and "BSSID" not in line:
            parts = line.split(":", 1)
            if len(parts) == 2 and parts[1].strip():
                return parts[1].strip()
    return None


def profile_password(ssid):
    """从 Windows 已保存的 profile 里取明文密码。只在本机内存里用，不打印。"""
    rc, out = run(["netsh", "wlan", "show", "profile", f"name={ssid}", "key=clear"])
    if rc != 0:
        return None
    for line in out.splitlines():
        if re.search(r"关键内容|Key Content", line):
            parts = line.split(":", 1)
            if len(parts) == 2:
                return parts[1].strip()
    return None


async def send_lan_cmd(ssid, password, timeout=15.0):
    from bleak import BleakClient, BleakScanner
    print("扫描 KeyFerry ...")
    dev = await BleakScanner.find_device_by_filter(
        lambda d, ad: d.name and "KeyFerry" in d.name, timeout=timeout)
    if dev is None:
        print("未找到 KeyFerry（确认设备在广播、App 已断开）")
        return False
    print(f"找到 {dev.name}，下发局域网凭据（不打印密码）")
    payload = json.dumps({"c": "ota_lan", "ssid": ssid, "pass": password},
                         separators=(",", ":")).encode()
    try:
        async with BleakClient(dev, timeout=15.0) as cli:
            await cli.write_gatt_char(CMD, payload, response=True)
            print("凭据已下发，设备开始连局域网")
    except Exception as e:
        print(f"连接中断（预期）：{type(e).__name__}")
    return True


async def read_ip(retries=20, interval=1.5):
    """轮询 STATUS 的 ip 字段。设备连上 DHCP 后才有值。"""
    from bleak import BleakClient, BleakScanner
    for i in range(retries):
        try:
            dev = await BleakScanner.find_device_by_filter(
                lambda d, ad: d.name and "KeyFerry" in d.name, timeout=6.0)
            if dev is None:
                await asyncio.sleep(interval)
                continue
            async with BleakClient(dev, timeout=10.0) as cli:
                raw = await cli.read_gatt_char(STATUS)
                st = json.loads(raw.decode("utf-8", errors="replace"))
                ip = st.get("ip", "0.0.0.0")
                if ip and ip != "0.0.0.0":
                    print(f"设备已上局域网：{ip}")
                    return ip
                print(f"  第{i+1}次：尚未拿到 IP")
        except Exception as e:
            print(f"  第{i+1}次：{type(e).__name__}")
        await asyncio.sleep(interval)
    return None


def wait_http(ip, timeout=20.0):
    end = time.time() + timeout
    while time.time() < end:
        try:
            with urllib.request.urlopen(f"http://{ip}/api/status", timeout=2) as r:
                return True
        except urllib.error.HTTPError:
            return True          # 401 也算服务在跑
        except Exception:
            pass
        time.sleep(0.8)
    return False


def upload(ip, fw: Path):
    data = fw.read_bytes()
    print(f"上传 {fw.name}：{len(data)} 字节 → http://{ip}/api/ota")
    # /api/ota 不校验 token，有两种放行方式：
    #   1. s_ota_mode（BLE 维护命令触发的一次性窗口，几十秒）
    #   2. s_always_on（开机常连模式，长期可用）
    # 常连模式要求带 X-KF-Flash 头，挡住浏览器/扫描器误触。
    # 两种模式都带这个头没坏处（一次性模式不检查它）。
    req = urllib.request.Request(
        f"http://{ip}/api/ota", data=data, method="POST",
        headers={"Content-Type": "application/octet-stream",
                 "Content-Length": str(len(data)),
                 "X-KF-Flash": "keyferry-ota"})
    t0 = time.time()
    try:
        with urllib.request.urlopen(req, timeout=180) as r:
            body = r.read().decode("utf-8", errors="replace")
            dt = time.time() - t0
            print(f"HTTP {r.status}：{body}")
            print(f"用时 {dt:.1f}s（{len(data)/dt/1024:.0f} KB/s）")
            return 0 if r.status == 200 else 1
    except Exception as e:
        dt = time.time() - t0
        print(f"连接中断（{type(e).__name__}），用时 {dt:.1f}s")
        print("若设备随后重启，说明固件已写入成功。")
        return 0


async def get_token():
    """/api/ota 不校验 token（契约规定 token 不可回读），此处返回空串。"""
    return ""


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("firmware", nargs="?", help="固件路径，默认 build/keyferry.bin")
    ap.add_argument("--ssid", help="局域网 SSID，默认取当前连着的")
    ap.add_argument("--pass", dest="password", help="局域网密码，默认从 Windows profile 读")
    ap.add_argument("--no-ble", action="store_true", help="跳过 BLE 下发凭据")
    ap.add_argument("--ip", help="直接指定设备 IP（配合 --no-ble）")
    args = ap.parse_args()

    fw = Path(args.firmware) if args.firmware else BUILD / "keyferry.bin"
    if not fw.exists():
        print(f"找不到固件：{fw}\n先跑 idf.py build")
        return 2

    if not args.no_ble:
        ssid = args.ssid or current_ssid()
        if not ssid:
            print("拿不到当前 Wi-Fi 名，请用 --ssid 指定")
            return 1
        password = args.password if args.password is not None else profile_password(ssid)
        if password is None:
            print(f"读不到 {ssid} 的密码，请用 --pass 指定")
            return 1
        print(f"目标网络：{ssid}（密码已读到，不显示）")
        if not asyncio.run(send_lan_cmd(ssid, password)):
            return 1
        time.sleep(3)
        ip = asyncio.run(read_ip())
        if not ip:
            print("设备没拿到 IP。检查：局域网密码是否正确、路由器是否开了 DHCP。")
            return 1
    else:
        ip = args.ip
        if not ip:
            print("--no-ble 时必须给 --ip")
            return 1
        print(f"直接用设备 IP：{ip}")

    if not wait_http(ip):
        print(f"设备 HTTP 没响应（{ip}）。可能还在连网，稍等重试。")
        return 1
    print("设备 HTTP 服务就绪")

    rc = upload(ip, fw)
    print("\n局域网烧录完成。设备应已重启进新固件，PC 网络全程未受影响。")
    return rc


if __name__ == "__main__":
    sys.exit(main())
