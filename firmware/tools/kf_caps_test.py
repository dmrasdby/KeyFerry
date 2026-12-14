#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""CapsLock 大小写补偿测试。

关键：发送前**不要重新激活窗口**（会破坏编辑区焦点）。
流程：移到空白区 → 点击编辑区 → WM_SETTEXT 清空 → 发送 → 读取。

用法：
  python kf_caps_test.py off    # CapsLock 关闭
  python kf_caps_test.py on     # CapsLock 开启
"""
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

u = ctypes.windll.user32
KU = 0x0002


def find_notepad():
    """找可见的记事本窗口，返回 hwnd。"""
    found = []

    def cb(hwnd, lp):
        if not u.IsWindowVisible(hwnd):
            return True
        c = ctypes.create_unicode_buffer(64)
        u.GetClassNameW(hwnd, c, 64)
        if c.value == "Notepad":
            found.append(hwnd)
        return True

    CB = ctypes.WINFUNCTYPE(ctypes.c_bool, ctypes.c_void_p, ctypes.c_void_p)
    u.EnumWindows(CB(cb), 0)
    return found[-1] if found else None


def move_and_focus(hwnd):
    """移到屏幕右侧空白区（避开「设置」等窗口）并点击编辑区。"""
    u.SetWindowPos(hwnd, 0, 1500, 150, 1000, 700, 0x0004)
    time.sleep(0.35)
    r = wt.RECT()
    u.GetWindowRect(hwnd, ctypes.byref(r))
    cx, cy = r.left + 400, r.top + 300
    u.SetCursorPos(cx, cy)
    time.sleep(0.15)
    u.mouse_event(0x0002, 0, 0, 0, 0)
    time.sleep(0.06)
    u.mouse_event(0x0004, 0, 0, 0, 0)
    time.sleep(0.5)
    return u.GetForegroundWindow() == hwnd


def edit_handle(hwnd):
    found = []

    def cb(h, l):
        c = ctypes.create_unicode_buffer(64)
        u.GetClassNameW(h, c, 64)
        if c.value in ("Edit", "RichEditD2DPT"):
            found.append(h)
        return True

    CB = ctypes.WINFUNCTYPE(ctypes.c_bool, ctypes.c_void_p, ctypes.c_void_p)
    u.EnumChildWindows(hwnd, CB(cb), 0)
    return found[0] if found else None


def clear_and_read(hwnd, clear=False):
    edit = edit_handle(hwnd)
    if not edit:
        return None
    if clear:
        u.SendMessageW(edit, 0x000C, 0, 0)   # WM_SETTEXT ""
        time.sleep(0.3)
        return ""
    buf = ctypes.create_unicode_buffer(4096)
    u.SendMessageW(edit, 0x000D, 4096, buf)   # WM_GETTEXT
    return buf.value


def set_caps(on):
    if bool(u.GetKeyState(0x14) & 1) != on:
        u.keybd_event(0x14, 0x3A, 0, 0)
        time.sleep(0.06)
        u.keybd_event(0x14, 0x3A, KU, 0)
        time.sleep(0.6)
    return bool(u.GetKeyState(0x14) & 1)


def frame(seq, mode, payload):
    return (seq.to_bytes(4, "little") + len(payload).to_bytes(2, "little")
            + bytes([mode]) + payload)


async def main():
    want_caps = (len(sys.argv) > 1 and sys.argv[1] == "on")
    print(f"CapsLock 设为: {'开' if set_caps(want_caps) else '关'}")

    hwnd = find_notepad()
    if not hwnd:
        print("找不到记事本")
        return 1
    print(f"记事本 hwnd={hwnd}")

    if not move_and_focus(hwnd):
        print("警告: 未能激活记事本")
    clear_and_read(hwnd, clear=True)
    print(f"清空后: [{clear_and_read(hwnd)}]")

    dev = await BleakScanner.find_device_by_filter(
        lambda d, ad: d.name and "KeyFerry" in d.name, timeout=15.0)
    if not dev:
        print("扫不到设备")
        return 1

    async with BleakClient(dev, timeout=20.0) as cli:
        cfg = json.dumps({"keyseq_tpl": "W500|{payload}", "key_delay": 60},
                         separators=(",", ":")).encode()
        await cli.write_gatt_char(CFG, cfg, response=True)
        await asyncio.sleep(0.5)

        st = json.loads((await cli.read_gatt_char(STATUS)).decode())
        seq = st["seq"] + 1
        payload = b"Hello World 123"
        print(f"发送: {payload.decode()}  (seq={seq})")
        await cli.write_gatt_char(TEXT, frame(seq, 1, payload), response=True)
        await asyncio.sleep(0.7)
        await cli.write_gatt_char(CMD, b'{"c":"go"}', response=True)
        await asyncio.sleep(9)

    got = clear_and_read(hwnd)
    print(f"记事本内容: [{got}]")
    print(f"期望: [Hello World 123]")
    print(f"结果: {'一致' if got == 'Hello World 123' else '不一致'}")
    return 0


if __name__ == "__main__":
    sys.exit(asyncio.run(main()))
