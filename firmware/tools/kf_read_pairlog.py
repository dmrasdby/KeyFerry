#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""读 KeyFerry 的 LOG 特征，重点看配对相关事件。

事件 2009 (KF_EVT_BLE_PAIR_DISP) 有两种来源：
  - 初始化时：seq=静态码值, a1=configure_static_passkey 返回值, a2=sm_static_passkey 标志
  - 配对时  ：a1=BLE_SM_IOACT_* 的 action 值
"""
import asyncio
import json
import sys

from bleak import BleakClient, BleakScanner

BASE = "4B464552-{:04x}-1000-8000-00805F9B34FB"
LOG = BASE.format(0x0007)

NAMES = {
    1000: "USB枚举", 1003: "USB拔出",
    2000: "BLE连接", 2001: "BLE断开", 2006: "加密成功", 2007: "加密失败",
    2008: "广播看门狗", 2009: "配对/静态码",
    3000: "收帧", 3001: "超长拒绝", 3002: "序号拒绝", 3003: "写盘OK", 3004: "进READY",
    4000: "键序开始", 4001: "键序单步失败", 4002: "键序完成", 4003: "用户取消",
    3010: "模板展开/按键统计",
    5000: "CFG变更", 6000: "HTTP", 7000: "OTA",
    9000: "固件启动",
}

IOACT = {
    0: "NONE", 1: "OOB", 2: "INPUT", 3: "DISP",
    4: "NUMCMP", 5: "OOB_SC", 6: "STATIC",
}


async def main():
    dev = await BleakScanner.find_device_by_filter(
        lambda d, ad: d.name and "KeyFerry" in d.name, timeout=15.0)
    if not dev:
        print("扫不到 KeyFerry（可能被手机占着连接，先断开手机蓝牙）")
        return 1

    async with BleakClient(dev, timeout=20.0) as cli:
        raw = await cli.read_gatt_char(LOG)
        text = raw.decode("utf-8", errors="replace")

        lines, buf = [], ""
        for ch in text:
            buf += ch
            if ch == "}":
                lines.append(buf)
                buf = ""

        print(f"共 {len(lines)} 条日志\n")

        print("=== 事件 2009（配对/静态码）全部明细 ===")
        found = False
        for ln in lines:
            try:
                j = json.loads(ln)
            except Exception:
                continue
            if j.get("code") != 2009:
                continue
            found = True
            seq = j.get("seq")
            a1 = j.get("a1")
            a2 = j.get("a2")
            if a2 in (0, 1) and seq == 123456:
                print(f"  [初始化] 静态码值={seq} API返回值={a1} sm_static_passkey={a2}")
            else:
                print(f"  [配对中] action={a1} ({IOACT.get(a1, '未知')})")
        if not found:
            print("  没有 2009 事件")

        print("\n=== 最近 20 条事件 ===")
        for ln in lines[-20:]:
            try:
                j = json.loads(ln)
            except Exception:
                continue
            c = j.get("code")
            tag = NAMES.get(c, "")
            print(f"  ts={j.get('ts'):>7} {c} {tag:<14} "
                  f"seq={j.get('seq')} len={j.get('len')} "
                  f"a1={j.get('a1')} a2={j.get('a2')}")
    return 0


sys.exit(asyncio.run(main()))
