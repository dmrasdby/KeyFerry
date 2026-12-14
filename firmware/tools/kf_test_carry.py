#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""KeyFerry 搬运功能测试（自动清理现场）。

流程：
  1. 关掉所有残留的「运行」对话框（命令失败时会留下，且会抢焦点）
  2. 用 Alt 技巧激活记事本
  3. 点击编辑区、清空
  4. 通过 BLE 发内容 + go
  5. 等待键序执行
  6. 读记事本内容 + 剪贴板 + 是否残留运行框

用法：
  python kf_test_carry.py --tpl "Shift|W300|Win+R|W500|{profile_cmd}|Enter|W800|Ctrl+V"
  python kf_test_carry.py --plain abc        # 直接输入模式测纯 ASCII
"""
import argparse
import asyncio
import ctypes
import ctypes.wintypes as wt
import json
import sys
import time

from bleak import BleakClient, BleakScanner

BASE = "4B464552-{:04x}-1000-8000-00805F9B34FB"
CFG = BASE.format(0x0005)
TEXT = BASE.format(0x0001)
CMD = BASE.format(0x0003)
STATUS = BASE.format(0x0004)

NOTEPAD_HWND = 197070
u = ctypes.windll.user32
KU = 0x0002


def close_run_dialogs():
    """关掉所有「运行」对话框（class #32770，标题为「运行」）。"""
    found = []

    def cb(hwnd, lp):
        if not u.IsWindowVisible(hwnd):
            return True
        c = ctypes.create_unicode_buffer(64)
        u.GetClassNameW(hwnd, c, 64)
        if c.value != "#32770":
            return True
        t = ctypes.create_unicode_buffer(256)
        u.GetWindowTextW(hwnd, t, 256)
        if t.value.strip() in ("运行", "Run"):
            found.append(hwnd)
        return True

    CB = ctypes.WINFUNCTYPE(ctypes.c_bool, ctypes.c_void_p, ctypes.c_void_p)
    u.EnumWindows(CB(cb), 0)
    for hwnd in found:
        u.PostMessageW(hwnd, 0x0010, 0, 0)
    if found:
        time.sleep(0.5)
    return len(found)


def count_run_dialogs():
    n = [0]

    def cb(hwnd, lp):
        if not u.IsWindowVisible(hwnd):
            return True
        c = ctypes.create_unicode_buffer(64)
        u.GetClassNameW(hwnd, c, 64)
        if c.value != "#32770":
            return True
        t = ctypes.create_unicode_buffer(256)
        u.GetWindowTextW(hwnd, t, 256)
        if t.value.strip() in ("运行", "Run"):
            n[0] += 1
            print(f"    运行框内容: {t.value[:70]}")
        return True

    CB = ctypes.WINFUNCTYPE(ctypes.c_bool, ctypes.c_void_p, ctypes.c_void_p)
    u.EnumWindows(CB(cb), 0)
    return n[0]


def activate_notepad():
    """Alt 技巧绕过前台锁定，激活记事本。"""
    u.keybd_event(0x12, 0x38, 0, 0)          # Alt 按下
    time.sleep(0.05)
    u.SetForegroundWindow(NOTEPAD_HWND)
    time.sleep(0.05)
    u.keybd_event(0x12, 0x38, KU, 0)         # Alt 松开
    time.sleep(0.5)
    return u.GetForegroundWindow() == NOTEPAD_HWND


def click_editor():
    """点一下记事本编辑区，确保焦点在文本区（不在菜单）。"""
    u.SetCursorPos(1100, 600)
    time.sleep(0.15)
    u.mouse_event(0x0002, 0, 0, 0, 0)
    time.sleep(0.05)
    u.mouse_event(0x0004, 0, 0, 0, 0)
    time.sleep(0.35)


def clear_notepad():
    u.keybd_event(0x11, 0x1D, 0, 0)
    u.keybd_event(0x41, 0x1E, 0, 0)
    time.sleep(0.04)
    u.keybd_event(0x41, 0x1E, KU, 0)
    u.keybd_event(0x11, 0x1D, KU, 0)
    time.sleep(0.1)
    u.keybd_event(0x2E, 0x53, 0, 0)
    time.sleep(0.04)
    u.keybd_event(0x2E, 0x53, KU, 0)
    time.sleep(0.3)


def read_notepad():
    """通过 UIA 读记事本文本（用 WM_GETTEXT 拿编辑控件内容）。"""
    # 找记事本的 Edit 子控件
    found = []

    def cb(hwnd, lp):
        c = ctypes.create_unicode_buffer(64)
        u.GetClassNameW(hwnd, c, 64)
        if c.value == "Edit":
            found.append(hwnd)
        return True

    CB = ctypes.WINFUNCTYPE(ctypes.c_bool, ctypes.c_void_p, ctypes.c_void_p)
    u.EnumChildWindows(NOTEPAD_HWND, CB(cb), 0)
    if not found:
        return None
    buf = ctypes.create_unicode_buffer(4096)
    u.SendMessageW(found[0], 0x000D, 4096, buf)   # WM_GETTEXT
    return buf.value


def frame(seq, mode, payload):
    return (seq.to_bytes(4, "little") + len(payload).to_bytes(2, "little")
            + bytes([mode]) + payload)


async def run(args):
    print("=== 1. 清理现场 ===")
    n = close_run_dialogs()
    print(f"  关闭了 {n} 个残留运行框")

    print("=== 2. 激活记事本 ===")
    if not activate_notepad():
        print("  [警告] 激活失败，尝试点击")
        click_editor()
    print(f"  前台是记事本: {u.GetForegroundWindow() == NOTEPAD_HWND}")
    click_editor()
    clear_notepad()

    print("=== 3. 连接设备 ===")
    dev = await BleakScanner.find_device_by_filter(
        lambda d, ad: d.name and "KeyFerry" in d.name, timeout=15.0)
    if not dev:
        print("  扫不到 KeyFerry")
        return 1

    async with BleakClient(dev, timeout=20.0) as cli:
        if args.tpl:
            body = json.dumps({"keyseq_tpl": args.tpl, "key_delay": args.delay},
                              separators=(",", ":")).encode()
            await cli.write_gatt_char(CFG, body, response=True)
            await asyncio.sleep(0.6)
            cfg = json.loads((await cli.read_gatt_char(CFG)).decode())
            print(f"  模板: {cfg.get('keyseq_tpl')}")

        payload = args.plain.encode() if args.plain else "中文搬运测试ABC".encode()
        st = json.loads((await cli.read_gatt_char(STATUS)).decode())
        seq = st["seq"] + 1
        print(f"  发送 seq={seq}: {payload.decode('utf-8', 'replace')}")

        # 重新确保记事本在前台（连 BLE 可能影响焦点）
        activate_notepad()
        click_editor()

        await cli.write_gatt_char(TEXT, frame(seq, 1, payload), response=True)
        await asyncio.sleep(0.8)
        await cli.write_gatt_char(CMD, b'{"c":"go"}', response=True)
        print("  已触发 go，等待键序执行…")
        await asyncio.sleep(args.wait)

    print("=== 4. 结果 ===")
    txt = read_notepad()
    print(f"  记事本内容: [{txt}]")
    try:
        cb = u.OpenClipboard(0)
        if cb:
            h = u.GetClipboardData(13)   # CF_UNICODETEXT
            if h:
                p = ctypes.windll.kernel32.GlobalLock(h)
                s = ctypes.wstring_at(p)
                ctypes.windll.kernel32.GlobalUnlock(h)
                print(f"  剪贴板: [{s}]  长度 {len(s)}")
            else:
                print("  剪贴板: (空)")
            u.CloseClipboard()
    except Exception as e:
        print(f"  剪贴板读取失败: {e}")

    print("  残留运行框:")
    nr = count_run_dialogs()
    print(f"  共 {nr} 个")
    if nr > 0:
        print("  => 命令执行失败（IME 把字母转成拼音了）")
    elif txt:
        print("  => 成功")
    return 0


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--tpl", help="设置键序模板")
    ap.add_argument("--plain", help="直接输入模式的 ASCII 内容")
    ap.add_argument("--delay", type=int, default=60)
    ap.add_argument("--wait", type=float, default=14)
    args = ap.parse_args()
    sys.exit(asyncio.run(run(args)))


if __name__ == "__main__":
    main()
