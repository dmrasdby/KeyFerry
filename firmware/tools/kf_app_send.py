#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""通过 adb 让 KeyFerry App 发送一段文本（绕过 PowerShell 引号与长度限制）。

用法：
  python kf_app_send.py "要发送的文本"
  python kf_app_send.py --long 500      # 生成 500 字节中文长文本
  python kf_app_send.py --file a.txt    # 从文件读
"""
import argparse
import base64
import subprocess
import sys
import time

ADB = "adb"  # 从 PATH 找；可用 --adb 覆盖
DEV = None   # 默认让 adb 自动选唯一设备；可用 --device 指定
ACT = "com.keyferry.app/.share.ShareReceiveActivity"


def adb(*args):
    prefix = [ADB] + (["-s", DEV] if DEV else [])
    return subprocess.run(prefix + list(args),
                          capture_output=True, text=True,
                          encoding="utf-8", errors="replace", check=False)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("text", nargs="?", default=None)
    ap.add_argument("--long", type=int, default=0, help="生成指定字节数的中文文本")
    ap.add_argument("--file", help="从文件读取文本")
    ap.add_argument("--wait", type=float, default=10.0, help="发送后等待秒数")
    ap.add_argument("--adb", default="adb", help="adb 路径，默认从 PATH 查找")
    ap.add_argument("--device", help="设备序列号，默认让 adb 自动选择")
    args = ap.parse_args()
    global ADB, DEV
    ADB = args.adb
    DEV = args.device

    if args.file:
        with open(args.file, encoding="utf-8") as f:
            text = f.read()
    elif args.long:
        unit = "长文本测试"
        n = max(1, args.long // len(unit.encode("utf-8")))
        text = unit * n
    elif args.text:
        text = args.text
    else:
        print("需要文本、--long 或 --file")
        return 2

    nbytes = len(text.encode("utf-8"))
    print(f"待发送 {nbytes} 字节")

    # 用 base64 写到设备，避免引号/换行/长度问题
    b64 = base64.b64encode(text.encode("utf-8")).decode()
    adb("shell", f"echo '{b64}' | base64 -d > /sdcard/kf_send.txt")
    r = adb("shell", "wc -c < /sdcard/kf_send.txt")
    print(f"设备侧临时文件: {r.stdout.strip()} 字节")

    # 用 am start 的 --es 传值，值从设备侧文件读（$(cat ...) 由设备端 sh 展开）
    cmd = ("am start -a android.intent.action.SEND -t text/plain "
           '--es android.intent.extra.TEXT "$(cat /sdcard/kf_send.txt)" '
           f"-n {ACT}")
    r = adb("shell", cmd)
    out = (r.stdout + r.stderr).strip()
    print(out.splitlines()[-1] if out else "(无输出)")

    time.sleep(args.wait)
    adb("shell", "rm -f /sdcard/kf_send.txt")
    return 0


if __name__ == "__main__":
    sys.exit(main())
