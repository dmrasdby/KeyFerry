#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""构建前补丁：把 esp_tinyusb 组件内置的 MSC 回调全部改成弱符号。

原因：esp_tinyusb v2.4 无条件把一批 tud_msc_*_cb 编译成**强符号**，而本项目用
片内 SRAM RAM 盘（契约要求掉电即失、不留明文、只读），必须自己实现这些回调。
其中 `tud_msc_test_unit_ready_cb` 是致命的一条：它按组件自己的 storage 句柄判断
介质是否就绪，我们没注册 storage，它就返回 false + MEDIUM_NOT_PRESENT，
Windows 于是把盘当成"无介质"，容量显示 0 字节、无法格式化、看不到 KF.txt。

改法：把组件里这些回调统一加 `__attribute__((weak))`，本项目的强定义优先，
组件实现留作兜底，两边都能链接。

🔴 必须在每次 `idf.py build` 前运行；组件管理器重新拉取 managed_components 后
   补丁会丢失，所以 build-and-flash 脚本会自动调用本文件。
   本脚本按"逐条函数签名"幂等：已带 weak 的会跳过，重复跑不会叠加。
"""

from pathlib import Path
import sys

MARKER = "/* KF_WEAK_PATCH: 由 patch_esp_tinyusb.py 自动加入，勿手动删除 */"

# 精确的函数定义前缀（出现在 .c 里、以 { 结束那一行）
TARGETS = [
    # ---- 数据通路 ----
    "int32_t tud_msc_write10_cb(uint8_t lun, uint32_t lba, uint32_t offset, uint8_t *buffer, uint32_t bufsize)",
    "int32_t tud_msc_read10_cb(uint8_t lun, uint32_t lba, uint32_t offset, void *buffer, uint32_t bufsize)",
    "void tud_msc_capacity_cb(uint8_t lun, uint32_t *block_count, uint16_t *block_size)",
    # ---- 介质就绪 / 描述 / 启停 ----
    # 🔴 test_unit_ready 不改 weak 的话，Windows 认定"无介质"，盘容量 0。
    "bool tud_msc_test_unit_ready_cb(uint8_t lun)",
    "void tud_msc_inquiry_cb(uint8_t lun, uint8_t vendor_id[8], uint8_t product_id[16], uint8_t product_rev[4])",
    "bool tud_msc_start_stop_cb(uint8_t lun, uint8_t power_condition, bool start, bool load_eject)",
    # 🔴 get_maxlun 组件版默认返回 1（= LUN 总数，TinyUSB 内部再 -1 回给主机）。
    # 本项目也返回 1，但要能覆盖，所以仍需 weak 化。
    "uint8_t tud_msc_get_maxlun_cb(void)",
    # 🔴 tud_msc_scsi_cb 已于 2026-12-10 从本列表移除：
    # 本项目的强定义放行 0x1E、其余返回 -1 且不设 sense key，
    # 而 0x1E 早被 TinyUSB proc_builtin_scsi 接管（是死代码），
    # 覆盖它只丢掉组件的 sense key 上报。改用组件 weak 实现即可。
]

WEAK = "__attribute__((weak))"


def patch_one(path: Path) -> int:
    """返回本次新加 weak 的函数个数（0 表示已全部打过）。"""
    text = path.read_text(encoding="utf-8")
    lines = text.splitlines(keepends=True)
    hit = 0
    for i, line in enumerate(lines):
        stripped = line.lstrip()
        for decl in TARGETS:
            if not stripped.startswith(decl):
                continue
            if WEAK in line:
                break  # 已经是 weak，跳过，避免叠加
            head, _, tail = decl.partition(" ")
            lines[i] = line.replace(decl, f"{head} {WEAK} {tail}", 1)
            hit += 1
            break
    if hit == 0:
        print(f"已打过补丁：{path}")
        return 0

    if MARKER not in text:
        lines.insert(0, MARKER + "\n")
    path.write_text("".join(lines), encoding="utf-8")
    print(f"已补丁：{path}（本次 {hit} 个回调）")
    return hit


def patch(root: Path) -> int:
    candidates = list(root.glob("managed_components/espressif__esp_tinyusb/tinyusb_msc.c"))
    if not candidates:
        candidates = list(root.glob("managed_components/**/tinyusb_msc.c"))
    if not candidates:
        print("提示：未找到 tinyusb_msc.c（组件尚未拉取），跳过补丁")
        return 0
    return sum(patch_one(p) for p in candidates)


if __name__ == "__main__":
    root = Path(sys.argv[1]) if len(sys.argv) > 1 else Path(__file__).resolve().parent
    n = patch(root)
    print(f"补丁完成，处理 {n} 个回调")
