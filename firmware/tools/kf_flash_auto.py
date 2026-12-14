#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""KeyFerry 免按键烧录 —— 局域网自动发现 + OTA。

配合固件的「开机常连局域网」模式：
设备上电就自动连 PC 所在的 Wi-Fi 并保持，本脚本扫局域网找到它、
直接 POST 固件。**全程不用碰设备、不用按键、不用先连 BLE。**

用法：
    python tools/kf_flash_auto.py              # 自动扫描并烧录
    python tools/kf_flash_auto.py --ip <device-ip>
    python tools/kf_flash_auto.py -f build/keyferry.bin

原理：
    1. 并发扫本机所在网段的 254 个地址，探测 GET /api/status；
    2. 命中后确认是 KeyFerry（返回 JSON 里含 "fw" 字段）；
    3. POST /api/ota 上传固件（带 X-KF-Flash 头）；
    4. 设备写入备用分区后自动重启，等待它重新上线。

为什么比 kf_ota_lan.py 更适合日常：
    那个脚本要先用 BLE 下发凭据（需要设备可被 BLE 连上）。
    这个脚本只要设备连在同一局域网，跟 BLE 状态无关。
"""
import argparse
import concurrent.futures
import socket
import sys
import time
import urllib.error
import urllib.request
from pathlib import Path

HDR = {"X-KF-Flash": "keyferry-ota"}
TIMEOUT_PROBE = 1.0
TIMEOUT_UPLOAD = 300


def local_networks():
    """返回本机所有 IPv4 网段的 /24 前缀列表（如 ['192.168.0']）。"""
    nets = []
    try:
        # 连一个外部地址拿到「出口网卡」的地址，不会真的发包
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.settimeout(0.2)
        try:
            s.connect(("8.8.8.8", 80))
            ip = s.getsockname()[0]
        finally:
            s.close()
        if ip and not ip.startswith("127."):
            nets.append(ip.rsplit(".", 1)[0])
    except OSError:
        pass

    # 再补上所有本地网卡（可能有多网段）
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            ip = info[4][0]
            if ip.startswith("127.") or ip.startswith("169.254."):
                continue
            prefix = ip.rsplit(".", 1)[0]
            if prefix not in nets:
                nets.append(prefix)
    except OSError:
        pass

    return nets


def probe(ip):
    """探测单个地址，命中返回 (ip, status_text)，否则 None。

    🔴 识别特征：
      GET /api/status → 401 "unauthorized"（业务端点要 Bearer token）
      GET /api/ota    → 405 "Specified method is invalid..."（只收 POST）

    两个特征同时成立才算命中。单独用 401 会误判任何要鉴权的 Web 服务，
    单独用 405 会误判任何只收 POST 的端点；组合起来足够特指。
    只认 200 会漏掉设备（业务端点要求 Bearer token）。"""
    try:
        req = urllib.request.Request(f"http://{ip}/api/status", headers=HDR)
        with urllib.request.urlopen(req, timeout=TIMEOUT_PROBE) as r:
            body = r.read()
            # 万一以后放开了 token，也能直接认出来
            if b'"fw"' in body:
                return (ip, body.decode("utf-8", "replace"))
    except urllib.error.HTTPError as e:
        if e.code != 401:
            return None
    except (urllib.error.URLError, OSError):
        return None

    # 第二重确认：/api/ota 对 GET 必须返回 405
    try:
        urllib.request.urlopen(f"http://{ip}/api/ota", timeout=TIMEOUT_PROBE)
    except urllib.error.HTTPError as e:
        if e.code == 405:
            return (ip, "在线（需 token）")
    except (urllib.error.URLError, OSError):
        pass
    return None


def discover(prefixes, quiet=False):
    """并发扫描，返回找到的设备列表 [(ip, status_bytes)]。"""
    targets = [f"{p}.{i}" for p in prefixes for i in range(1, 255)]
    if not quiet:
        print(f"扫描 {len(targets)} 个地址（网段 {', '.join(prefixes)}）…")
    found = []
    with concurrent.futures.ThreadPoolExecutor(max_workers=128) as ex:
        for res in ex.map(probe, targets):
            if res:
                found.append(res)
    return found


def upload(ip, fw: Path):
    data = fw.read_bytes()
    print(f"上传 {fw.name}：{len(data)} 字节 → http://{ip}/api/ota")
    req = urllib.request.Request(
        f"http://{ip}/api/ota", data=data, method="POST",
        headers={"Content-Type": "application/octet-stream",
                 "Content-Length": str(len(data)),
                 "X-KF-Flash": "keyferry-ota"})
    t0 = time.time()
    try:
        with urllib.request.urlopen(req, timeout=TIMEOUT_UPLOAD) as r:
            body = r.read().decode("utf-8", errors="replace")
            dt = time.time() - t0
            print(f"HTTP {r.status}：{body}")
            print(f"用时 {dt:.1f}s（{len(data) / dt / 1024:.0f} KB/s）")
            return r.status == 200
    except urllib.error.HTTPError as e:
        print(f"HTTP {e.code}：{e.read().decode('utf-8', errors='replace')}")
        return False
    except (urllib.error.URLError, OSError) as e:
        print(f"上传失败：{e}")
        return False


def wait_back(prefixes, timeout=60):
    """等设备重启后重新上线。"""
    print("等待设备重启…", end="", flush=True)
    t0 = time.time()
    while time.time() - t0 < timeout:
        time.sleep(3)
        print(".", end="", flush=True)
        if discover(prefixes, quiet=True):
            print(" 已重新上线")
            return True
    print(" 超时（设备可能没连回 Wi-Fi，请检查电源与凭据）")
    return False


def main():
    ap = argparse.ArgumentParser(
        description="KeyFerry 免按键烧录：局域网自动发现 + OTA")
    ap.add_argument("firmware", nargs="?",
                    help="固件路径，默认 build/keyferry.bin")
    ap.add_argument("--ip", help="跳过扫描，直接指定设备 IP")
    ap.add_argument("--no-wait", action="store_true",
                    help="上传完不等设备重新上线")
    args = ap.parse_args()

    fw = Path(args.firmware) if args.firmware else Path("build/keyferry.bin")
    if not fw.is_absolute():
        # 允许从项目根或 firmware 目录调用
        for cand in (fw, Path(__file__).resolve().parent.parent / fw):
            if cand.exists():
                fw = cand
                break
    if not fw.exists():
        print(f"找不到固件：{fw}")
        print("请先 idf.py build，或用参数指定路径")
        return 1

    print(f"固件：{fw}（{fw.stat().st_size} 字节）")

    prefixes = local_networks()
    if not prefixes:
        print("拿不到本机网段，请用 --ip 指定设备地址")
        return 1

    if args.ip:
        devices = [(args.ip, b"")]
        print(f"使用指定地址 {args.ip}")
    else:
        devices = discover(prefixes)

    if not devices:
        print("局域网里没找到 KeyFerry。可能原因：")
        print("  1. 设备还没连上 Wi-Fi（首次需要先配网：App → 设置 → 局域网）")
        print("  2. 固件版本旧，没有「开机常连」功能（需先 USB 烧一次）")
        print("  3. 设备与 PC 不在同一网段")
        return 1

    if len(devices) > 1:
        print(f"找到 {len(devices)} 台设备，请用 --ip 指定：")
        for ip, body in devices:
            print(f"  {ip}  {body.decode('utf-8', 'replace')[:100]}")
        return 1

    ip, body = devices[0]
    print(f"找到设备 {ip}")
    print(f"  当前状态：{body}")

    if not upload(ip, fw):
        return 1

    print("烧录完成。设备正在重启到新固件。")
    if not args.no_wait:
        wait_back(prefixes)
    return 0


if __name__ == "__main__":
    sys.exit(main())
