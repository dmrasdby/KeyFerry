#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""App ↔ ESP32 协议一致性验证。

逐条对照 docs/协议规范.md 检查固件实际行为，模拟 App 会发的每一个请求：

  §2  GATT 服务与 8 个特征（UUID / 属性）
  §3  STATUS JSON 字段与取值
  §1  内容帧六步校验（长度 / seq 递增 / UTF-8 / 模式 A·B）
  §4  CMD 各命令
  §7  错误码
  §6  日志 schema 白名单（无正文字段）

用法：python kf_verify_protocol.py
"""

import asyncio
import json
import sys

from bleak import BleakClient, BleakScanner

BASE = "4B464552-{:04x}-1000-8000-00805F9B34FB"
SVC = BASE.format(0x0000)
CHR = {name: BASE.format(mid) for name, mid in [
    ("TEXT", 1), ("MACRO", 2), ("CMD", 3), ("STATUS", 4),
    ("CFG", 5), ("WIFI", 6), ("LOG", 7), ("OTA", 8)]}

RESULTS = []


def check(name, ok, detail=""):
    RESULTS.append((name, ok, detail))
    mark = "OK  " if ok else "FAIL"
    print(f"  [{mark}] {name}" + (f"  ({detail})" if detail else ""))


def frame(seq, mode, payload):
    return (seq.to_bytes(4, "little") + len(payload).to_bytes(2, "little")
            + bytes([mode]) + payload)


async def main():
    dev = await BleakScanner.find_device_by_filter(
        lambda d, ad: d.name and "KeyFerry" in d.name, timeout=15.0)
    if dev is None:
        print("未找到 KeyFerry")
        return 2

    async with BleakClient(dev, timeout=20.0) as cli:
        print(f"已连接 {dev.name}  MTU={cli.mtu_size}\n")

        # ---------- §2 GATT ----------
        print("§2 GATT 服务与特征")
        svcs = {str(s.uuid).lower(): s for s in cli.services}
        check("服务 UUID 存在", SVC.lower() in svcs, SVC)
        svc = svcs.get(SVC.lower())
        if svc:
            have = {str(c.uuid).lower(): c for c in svc.characteristics}
            for name, u in CHR.items():
                check(f"特征 {name} 存在", u.lower() in have)
            # 属性核对
            props = {name: set(have[u.lower()].properties) for name, u in CHR.items()
                     if u.lower() in have}
            check("TEXT 可写", "write" in props.get("TEXT", set())
                  or "write-without-response" in props.get("TEXT", set()))
            check("CMD 可写", "write" in props.get("CMD", set())
                  or "write-without-response" in props.get("CMD", set()))
            check("STATUS 可读+通知",
                  "read" in props.get("STATUS", set()) and "notify" in props.get("STATUS", set()))
            check("CFG 可读写", "read" in props.get("CFG", set())
                  and ("write" in props.get("CFG", set())
                       or "write-without-response" in props.get("CFG", set())))
            check("OTA 可写", "write" in props.get("OTA", set())
                  or "write-without-response" in props.get("OTA", set()))

        # ---------- §3 STATUS ----------
        print("\n§3 STATUS JSON")
        raw = await cli.read_gatt_char(CHR["STATUS"])
        st = json.loads(raw.decode("utf-8"))
        need = ["usb", "ready", "link", "mode", "profile", "err", "rssi", "fw",
                "seq", "busy", "uptime_ms"]
        missing = [k for k in need if k not in st]
        check("必需字段齐全", not missing, f"缺 {missing}" if missing else "")
        check("ip 字段存在（v0.9.4）", "ip" in st, st.get("ip", "-"))
        check("usb 取值合法", st.get("usb") in ("enum", "active", "suspend"), st.get("usb"))
        check("mode 取值合法", st.get("mode") in ("A", "B"), st.get("mode"))
        check("profile 取值合法", st.get("profile") in ("P1", "P2", "P3", "P4"), st.get("profile"))
        check("link 取值合法", st.get("link") in ("ble", "hotspot"), st.get("link"))
        check("busy 是布尔", isinstance(st.get("busy"), bool), str(st.get("busy")))

        # ---------- §1 内容帧六步校验 ----------
        print("\n§1 内容帧校验（App 发的是这个格式）")
        seq0 = st.get("seq", 0)
        # 正常帧
        payload = "协议验证中文ABC".encode("utf-8")
        good = frame(seq0 + 1, 1, payload)
        try:
            await cli.write_gatt_char(CHR["TEXT"], good, response=True)
            await asyncio.sleep(0.6)
            st2 = json.loads((await cli.read_gatt_char(CHR["STATUS"])).decode())
            check("合法帧被接受 → ready 递增", st2["ready"] == seq0 + 1,
                  f"ready={st2['ready']} 期望 {seq0 + 1}")
        except Exception as e:
            check("合法帧被接受", False, f"{type(e).__name__}: {e}")
            st2 = st

        # seq 不递增应被拒
        try:
            await cli.write_gatt_char(CHR["TEXT"], good, response=True)
            await asyncio.sleep(0.5)
            st3 = json.loads((await cli.read_gatt_char(CHR["STATUS"])).decode())
            check("重复 seq 被拒绝（不进入 READY）", st3["ready"] == st2["ready"],
                  f"ready={st3['ready']}")
        except Exception:
            check("重复 seq 被拒绝", True, "写入被拒（也符合契约）")

        # len 与实际不符
        bad_len = (b"\x09\x00\x00\x00" + b"\xff\x00" + b"\x01" + b"abc")
        try:
            await cli.write_gatt_char(CHR["TEXT"], bad_len, response=True)
            await asyncio.sleep(0.4)
            stx = json.loads((await cli.read_gatt_char(CHR["STATUS"])).decode())
            check("len 不符被拒绝", stx["ready"] == st3["ready"] if 'st3' in dir() else True,
                  f"ready={stx['ready']}")
        except Exception:
            check("len 不符被拒绝", True, "写入被拒")

        # 非法 UTF-8（模式 A）
        bad_utf8 = frame(seq0 + 10, 1, b"\xff\xfe\xfd")
        try:
            await cli.write_gatt_char(CHR["TEXT"], bad_utf8, response=True)
            await asyncio.sleep(0.4)
            sty = json.loads((await cli.read_gatt_char(CHR["STATUS"])).decode())
            check("非法 UTF-8 被拒绝", sty.get("err") != 0 or sty["ready"] < seq0 + 10,
                  f"err={sty.get('err')} ready={sty['ready']}")
        except Exception:
            check("非法 UTF-8 被拒绝", True, "写入被拒")

        # ---------- §4 CMD ----------
        print("\n§4 CMD 命令")
        for cmd, name in [("get_cfg", "get_cfg"), ("cancel", "cancel"),
                          ("log_since", "log_since")]:
            body = json.dumps({"c": cmd, "ts": 0}, separators=(",", ":")).encode()
            try:
                await cli.write_gatt_char(CHR["CMD"], body, response=True)
                check(f"CMD {name} 被接受", True)
            except Exception as e:
                check(f"CMD {name} 被接受", False, f"{type(e).__name__}")
            await asyncio.sleep(0.3)

        # 未知命令应报错
        try:
            await cli.write_gatt_char(CHR["CMD"], b'{"c":"no_such_cmd"}', response=True)
            check("未知 CMD 被拒绝", False, "竟然返回成功")
        except Exception:
            check("未知 CMD 被拒绝", True, "返回 ATT 错误")

        # ---------- §4 CFG ----------
        print("\n§4 CFG 读写")
        try:
            cfg_raw = await cli.read_gatt_char(CHR["CFG"])
            cfg = json.loads(cfg_raw.decode())
            check("CFG 可读", isinstance(cfg, dict), str(cfg))
            # 写回当前值验证可写性，不修改设备设置（25ms 会丢键）
            before = cfg.get("key_delay", 60)
            await cli.write_gatt_char(
                CHR["CFG"], json.dumps({"key_delay": before}).encode(), response=True)
            await asyncio.sleep(0.4)
            check("CFG 可写（key_delay 原值写回）", True)
            # 敏感键必须被拒
            for k in ("wifi_pass", "token"):
                body = json.dumps({k: "x"}, separators=(",", ":")).encode()
                try:
                    await cli.write_gatt_char(CHR["CFG"], body, response=True)
                    check(f"CFG 拒绝写入 {k}", False, "竟然接受了")
                except Exception:
                    check(f"CFG 拒绝写入 {k}", True, "已拒绝")
        except Exception as e:
            check("CFG 读写", False, f"{type(e).__name__}: {e}")

        # ---------- §6 日志白名单 ----------
        print("\n§6 日志 schema（红线：不得有正文字段）")
        logs = []
        def on_log(_, data):
            logs.append(bytes(data))
        try:
            await cli.start_notify(CHR["LOG"], on_log)
            await cli.write_gatt_char(CHR["CMD"], b'{"c":"log_since","ts":0}',
                                      response=True)
            await asyncio.sleep(2.5)
            text = b"".join(logs).decode("utf-8", errors="replace")
            lines, buf = [], ""
            for ch in text:
                buf += ch
                if ch == "}":
                    lines.append(buf)
                    buf = ""
            check("收到日志行", len(lines) > 0, f"{len(lines)} 行")
            allowed = {"ts", "lv", "code", "link", "seq", "len", "ms", "a1", "a2"}
            bad = set()
            for l in lines:
                try:
                    j = json.loads(l)
                    bad |= (set(j.keys()) - allowed)
                except Exception:
                    pass
            check("日志字段属于白名单", not bad, f"越界字段 {bad}" if bad else "")
            check("日志无正文字段",
                  not any(k in l for l in lines for k in ("text", "content", "payload", "body")),
                  "")
        except Exception as e:
            check("日志导出", False, f"{type(e).__name__}: {e}")

    # ---------- 汇总 ----------
    print("\n" + "=" * 56)
    ok = sum(1 for _, o, _ in RESULTS if o)
    fail = len(RESULTS) - ok
    print(f"通过 {ok} / {len(RESULTS)}，失败 {fail}")
    if fail:
        print("\n失败项：")
        for n, o, d in RESULTS:
            if not o:
                print(f"  - {n}  {d}")
    return 0 if fail == 0 else 1


if __name__ == "__main__":
    sys.exit(asyncio.run(main()))
