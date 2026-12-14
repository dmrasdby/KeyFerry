"""临时验证工具：从 Windows 直接连 KeyFerry 的 BLE，读 STATUS 并发 CMD go。
用于 P1 链路的基础连通性检查。"""
import asyncio
import json
import sys

from bleak import BleakClient, BleakScanner

BASE = "4B464552-{:04x}-1000-8000-00805F9B34FB"
SVC  = BASE.format(0x0000)
TEXT = BASE.format(0x0001)
MACRO= BASE.format(0x0002)
CMD  = BASE.format(0x0003)
STATUS = BASE.format(0x0004)
CFG  = BASE.format(0x0005)
WIFI = BASE.format(0x0006)
LOG  = BASE.format(0x0007)
OTA  = BASE.format(0x0008)


async def main():
    action = sys.argv[1] if len(sys.argv) > 1 else "status"
    print("扫描 KeyFerry ...")
    dev = await BleakScanner.find_device_by_filter(
        lambda d, ad: d.name and "KeyFerry" in d.name, timeout=15.0)
    if dev is None:
        print("未找到 KeyFerry")
        return 1
    print(f"找到 {dev.name} [{dev.address}]")

    async with BleakClient(dev, timeout=20.0) as cli:
        print("已连接, mtu =", cli.mtu_size)

        if action == "status":
            raw = await cli.read_gatt_char(STATUS)
            print("STATUS 原始:", raw.hex())
            try:
                print("STATUS JSON:", json.loads(raw.decode("utf-8")))
            except Exception as e:
                print("解析失败:", e, raw[:200])

        elif action == "go":
            payload = json.dumps({"c": "go"}, separators=(",", ":")).encode()
            print("写 CMD:", payload)
            await cli.write_gatt_char(CMD, payload, response=True)
            print("已发送 go")
            await asyncio.sleep(0.5)
            raw = await cli.read_gatt_char(STATUS)
            print("STATUS:", raw.decode("utf-8", errors="replace"))

        elif action == "cancel":
            payload = json.dumps({"c": "cancel"}, separators=(",", ":")).encode()
            await cli.write_gatt_char(CMD, payload, response=True)
            print("已发送 cancel")

        elif action == "text":
            text = sys.argv[2] if len(sys.argv) > 2 else "测试"
            seq = int(sys.argv[3]) if len(sys.argv) > 3 else 1
            data = text.encode("utf-8")
            # 契约 §1：7 字节头 = seq(4 LE) + len(2 LE) + mode(1)
            mode = int(sys.argv[4]) if len(sys.argv) > 4 else 0x01
            frame = seq.to_bytes(4, "little") + len(data).to_bytes(2, "little") + \
                    bytes([mode]) + data
            print("写 TEXT 帧:", frame.hex())
            await cli.write_gatt_char(TEXT, frame, response=True)
            await asyncio.sleep(0.5)
            raw = await cli.read_gatt_char(STATUS)
            print("STATUS:", raw.decode("utf-8", errors="replace"))

        else:
            print("未知动作:", action)
            return 2
    return 0


if __name__ == "__main__":
    sys.exit(asyncio.run(main()))
