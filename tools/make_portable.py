#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""KeyFerry 便携源码包生成与校验工具。

把本项目的文档与文本源码打包成 dist/ 下的离线源码快照，供手动复制查阅。
纯标准库，Windows 与 Linux 均可运行。

规则以 docs/协议规范.md §11 为准。绝不把正文、凭据、构建产物打进包里。
"""

from __future__ import annotations

import argparse
import hashlib
import re
import shutil
import sys
from datetime import datetime, timezone
from pathlib import Path

VERSION = "v0.9"

# 只收文本源码 + 文档 + 构建配置
EXT_WHITELIST = {
    ".md", ".c", ".h", ".kt", ".kts", ".gradle", ".toml", ".properties",
    ".xml", ".json", ".yml", ".yaml", ".csv", ".txt", ".py", ".sh",
    # PC 端脚本（KF-COM.BAT 串口 / KF-UFD.BAT+KF-UFD.PS1 U盘）是这些扩展名，不加会被静默丢弃。
    ".cmd", ".ps1", ".cs",
    ".bat", ".pro",
}
NAME_WHITELIST = {
    "CMakeLists.txt", "gradlew", "gradlew.bat", "Makefile", "Dockerfile",
    ".gitignore", "requirements.txt",
    # 后缀不是常规文本格式、但属于构建必需配置的文件
    "sdkconfig.defaults", "sdkconfig.dev.defaults", "partitions.csv",
    "gradle.properties", "local.properties.example",
}

# 目录名命中即整棵跳过。
# 🔴 不要把 log / logs 放进来：App 的源码包就叫 `.../app/log/`（Logger.kt 等），
#    一刀切会把整个日志模块源码从便携包里删掉。运行日志靠 .log 后缀排除即可。
DIR_EXCLUDE = {
    "build", ".gradle", ".git", ".idea", ".kotlin", "dist", "node_modules",
    "__pycache__", ".venv", "capture", "captures", ".cxx",
}
# 文件名后缀命中即跳过
EXT_EXCLUDE = {
    ".jks", ".keystore", ".bin", ".elf", ".apk", ".aab", ".jar", ".class",
    ".dex", ".so", ".o", ".a", ".log", ".png", ".jpg", ".jpeg", ".webp",
    ".ico", ".zip", ".tar", ".gz", ".pdf", ".lock", ".iml",
}
# 文件名命中即跳过
NAME_EXCLUDE_EXACT = {
    "local.properties", "sdkconfig", "sdkconfig.old", "gradle-wrapper.jar",
    "keystore.properties", ".DS_Store", "Thumbs.db",
}
# 文件名含这些词即跳过（凭据类文件）
NAME_CREDENTIAL_HINTS = ("secret_", "password", "credential", "keystore", "wifi_pass")

# 日志字段白名单（协议规范 §6）；出现这些词之外的「正文类」字段名即判定违规
LOG_FORBIDDEN_WORDS = ("text", "content", "payload", "title", "wifi_pass", "token")

MAX_FILE_BYTES = 1 * 1024 * 1024
MAX_TOTAL_BYTES = 5 * 1024 * 1024

# 便携包内的源码根目录
SOURCE_DIRS = ("docs", "firmware", "app", "tools")


def _say(msg: str) -> None:
    print(msg, flush=True)


def _sha256(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def _is_excluded_dir(name: str) -> bool:
    return name in DIR_EXCLUDE


def _is_candidate(path: Path) -> tuple[bool, str]:
    """返回 (是否收录, 排除原因)。原因仅用于报告，不含文件内容。"""
    name = path.name
    lower = name.lower()
    suffix = path.suffix.lower()

    if name in NAME_EXCLUDE_EXACT:
        return False, "构建产物或凭据文件名"
    if any(hint in lower for hint in NAME_CREDENTIAL_HINTS):
        return False, "文件名含凭据线索"
    if suffix in EXT_EXCLUDE:
        return False, "二进制或日志后缀"
    if name in NAME_WHITELIST:
        return True, ""
    if suffix in EXT_WHITELIST:
        return True, ""
    return False, "非白名单扩展名"


def _has_credential_assignment(path: Path, data: bytes) -> bool:
    """只检查配置类文件里形如 `key = 明文值` 的赋值。

    Markdown 文档里出现 wifi_pass / token 是字段说明，不是凭据，不能误判跳过。
    """
    if path.suffix.lower() not in {".properties", ".yml", ".yaml", ".toml", ".json", ".env"}:
        return False
    try:
        text = data.decode("utf-8")
    except UnicodeDecodeError:
        return True  # 非 UTF-8 的配置文件不收
    pattern = re.compile(
        r"^\s*[\w.\-]*(pass|passwd|password|secret|token|key)[\w.\-]*\s*[:=]\s*\S+",
        re.IGNORECASE | re.MULTILINE,
    )
    return bool(pattern.search(text))


def _collect(root: Path) -> tuple[list[tuple[str, bytes]], list[tuple[str, str]]]:
    """收集 (包内相对路径, 字节内容)；同时返回排除清单 (相对路径, 原因)。"""
    files: list[tuple[str, bytes]] = []
    excluded: list[tuple[str, str]] = []

    for dir_name in SOURCE_DIRS:
        base = root / dir_name
        if not base.is_dir():
            _say(f"提示：目录 {dir_name}/ 尚不存在，跳过")
            continue
        for path in sorted(base.rglob("*")):
            if not path.is_file():
                continue
            rel = path.relative_to(root).as_posix()
            parts = path.relative_to(base).parts
            if any(_is_excluded_dir(p) for p in parts[:-1]):
                excluded.append((rel, "排除目录"))
                continue
            ok, reason = _is_candidate(path)
            if not ok:
                excluded.append((rel, reason))
                continue
            data = path.read_bytes()
            if _has_credential_assignment(path, data):
                excluded.append((rel, "疑似明文凭据赋值"))
                continue
            if len(data) > MAX_FILE_BYTES:
                raise ValueError(f"单文件超过 1MB：{rel}（{len(data)} 字节）")
            files.append((rel, data))

    files.sort(key=lambda item: item[0])
    total = sum(len(data) for _, data in files)
    if total > MAX_TOTAL_BYTES:
        raise ValueError(f"总包超过 5MB：{total} 字节")
    return files, excluded


def _manifest_text(files: list[tuple[str, bytes]], version: str) -> str:
    now_utc = datetime.now(timezone.utc).strftime("%Y-%m-%d %H:%M:%S UTC")
    now_local = datetime.now().strftime("%Y-%m-%d %H:%M:%S")
    total = sum(len(data) for _, data in files)
    lines = [
        "# KeyFerry 便携源码包 MANIFEST",
        "",
        f"- 版本：{version}",
        f"- 生成时间（UTC）：{now_utc}",
        f"- 生成时间（本机）：{now_local}",
        f"- 文件总数：{len(files)}",
        f"- 总字节数：{total}",
        "",
        "| 相对路径 | 字节数 | sha256 |",
        "|---|---|---|",
    ]
    for rel, data in files:
        lines.append(f"| {rel} | {len(data)} | {_sha256(data)} |")
    lines += [
        "",
        "## 回传核对",
        "",
        "在离线快照中修改后，把整个目录复制回生成快照的机器，逐项比对本表 sha256 即可列出差异。",
        "**不自动合并**，由人决定取舍。重新生成快照用 `tools/make_portable.py`。",
        "",
    ]
    return "\n".join(lines)


def _readme_text(version: str) -> str:
    return f"""# KeyFerry 便携源码包 · 离线快照阅读入口

版本 {version}。本目录是**离线旁路**，不参与运行时数据流。

## 1. 这个项目在做什么

一块 ESP32-S3-WROOM-1-N16R8 常驻插在台式机 USB 口，默认枚举为**纯 USB HID 键盘**。
手机 App 经 BLE 把文本送给设备，App 侧完成编码，设备按模板 `W400|{payload_direct}`
逐键敲进目标窗口。App 首页五种输入方式（脚本串口 / 脚本U盘 / GBK 简体 / Unicode / VUC 拼音，默认脚本串口）见
`docs/输入模式系统适配.md`；脚本模式（串口 CDC / U 盘 MSC）见 `docs/协议规范.md` §13。

目标机约束：不新增网卡、不接入内网、不连外网；不装驱动、不改注册表；
手机与任何硬件不得进入内网。

**ESP32 ↔ 电脑永远 USB；手机 ↔ ESP32 只走 BLE。**

## 2. 目录地图

| 路径 | 管什么 |
|---|---|
| `docs/协议规范.md` | **★ 三端唯一契约**：UUID、内容帧、字段、事件码、错误码、分区表 |
| `docs/输入模式系统适配.md` | 五种输入方式、脚本模式与 Win8/10/11 适配 |
| `firmware/main/` | ESP-IDF 固件：`usb_device` / `msc_ramdisk` / `keyseq` / `ble_svc` / `wifi_sta` / `transport` / `cfg` / `logbuf` / `macro` / `ota` |
| `firmware/partitions.csv` | 16MB Flash 分区，改它需整片烧录 |
| `app/app/src/main/` | 原生 Kotlin + Compose App：`ui/` `transport/` `data/` `log/` `encode/` `service/` |
| `tools/make_portable.py` | 本包的生成与校验工具（纯标准库） |
| `MANIFEST.md` | 每个文件的相对路径、字节数、sha256 |
| `EXPORT-LOG.md` | 只记生成元数据，不含任何源码内容 |

## 3. 🔴 离线快照只做阅读与编辑，不做编译

`idf.py build` 与 `:app:assembleDebug` 需要 Android SDK / ESP-IDF 环境，
**在开发机上执行**；离线快照内不提供构建环境。

## 4. 红线（改动前先读）

- **日志永不记录正文**：字段只有 `ts/lv/code/link/seq/len/ms/a1/a2`；
  禁止写文本正文、常用文本正文、源码内容、热点密码、token、BLE 密钥。
  **且不提供正文开关**——日志始终开启，只有查看/导出/清空。
- **`KF.txt` 强制 UTF-8 带 BOM + CRLF**，BOM 不是可配置项，否则中文会乱码。
- **改字段先改 `docs/协议规范.md`，再同步固件与 App 两端**。
- 不做 ESP32 AP 链路、不做 Flutter、不做自动回流合并、不做 ESP32 源码盘。
- App 不参与本目录同步；本目录由用户手动复制。

## 5. 回传闭环

1. 在离线快照里改 `.kt` / `.c` / `.md`
2. 把**整个目录**复制回生成快照的机器
3. 对照 `MANIFEST.md` 的 sha256 列出差异
4. **由人决定取舍，不自动合并**
5. 重新生成快照：`python tools/make_portable.py`

## 6. 命令（Python 3，纯标准库）

```
python tools/make_portable.py
python tools/make_portable.py --verify
```

如本机 `python` 指向其他版本，请改用对应的 Python 3 解释器。
"""


def _export_log_text(files: list[tuple[str, bytes]], excluded: list[tuple[str, str]], version: str) -> str:
    total = sum(len(data) for _, data in files)
    return "\n".join([
        "# EXPORT-LOG（只记元数据，不含任何源码内容）",
        "",
        f"- 版本：{version}",
        f"- 生成时间：{datetime.now().strftime('%Y-%m-%d %H:%M:%S')}",
        f"- 文件数：{len(files)}",
        f"- 总字节数：{total}",
        f"- 排除项数量：{len(excluded)}",
        "",
    ])


def generate(root: Path, out: Path, version: str, force: bool) -> int:
    try:
        files, excluded = _collect(root)
    except ValueError as exc:
        _say(f"错误：{exc}")
        return 1

    if out.exists():
        if not force:
            _say(f"错误：输出目录已存在：{out}")
            _say("为避免覆盖已回传的改动，请先移走该目录，或加 --force 明确覆盖。")
            return 2
        _say(f"警告：--force 已指定，将删除并重建 {out}")
        shutil.rmtree(out)
    out.mkdir(parents=True)

    for rel, data in files:
        dest = out / rel
        dest.parent.mkdir(parents=True, exist_ok=True)
        dest.write_bytes(data)

    (out / "MANIFEST.md").write_text(
        _manifest_text(files, version), encoding="utf-8")
    (out / "项目说明.md").write_text(
        _readme_text(version), encoding="utf-8")
    (out / "EXPORT-LOG.md").write_text(
        _export_log_text(files, excluded, version), encoding="utf-8")

    _say(f"完成：{out}")
    _say(f"收录 {len(files)} 个文件，共 {sum(len(d) for _, d in files)} 字节；排除 {len(excluded)} 项")
    for rel, reason in excluded[:20]:
        _say(f"  排除 {rel}：{reason}")
    if len(excluded) > 20:
        _say(f"  ……另有 {len(excluded) - 20} 项未列出")
    return 0


def _check_log_schema(root: Path) -> list[str]:
    """静态检查日志 schema 是否夹带正文字段名。

    只检查「日志 schema 的定义点」，不扫业务代码：
    - 固件 logbuf.c/.h 的 JSONL 格式化字符串与记录体字段
    - App 的 LogEntry.kt 字段声明、Logger.kt 方法签名、LogExporter.kt 的 JSON 键

    🔴 不扫 transport.c 之类业务文件：那里的 `payload` 是内容帧的合法变量名，
       扫进去只会假阳性。测试目录也不扫——测试里会显式列出禁词清单用于断言。
    """
    problems: list[str] = []

    fw = root / "firmware" / "main"
    app_src = root / "app" / "app" / "src" / "main" / "java"
    candidates: list[Path] = []
    if fw.is_dir():
        fw_files = list(fw.glob("*.c")) + list(fw.glob("*.h"))
        candidates += [p for p in fw_files if p.name.startswith("logbuf")]
    if app_src.is_dir():
        candidates += [p for p in app_src.rglob("*.kt")
                       if "test" not in p.parts
                       and p.name in {"LogEntry.kt", "Logger.kt", "LogExporter.kt", "LogDao.kt"}]

    # 只匹配「JSON 键 / Room 列名 / 字段声明」这三种确属 schema 的写法
    patterns = [
        re.compile(r'"(\w+)"\s*:'),                       # JSONL 或 JSON 键
        re.compile(r'@ColumnInfo\(name\s*=\s*"(\w+)"'),  # Room 列名
        re.compile(r'\bval\s+(\w+)\s*:'),                # Kotlin 字段声明
    ]
    for path in sorted(set(candidates)):
        text = path.read_text(encoding="utf-8", errors="replace")
        for i, line in enumerate(text.splitlines(), 1):
            stripped = line.strip()
            if stripped.startswith(("//", "*", "/*", "#")):
                continue
            for pat in patterns:
                for word in pat.findall(line):
                    if word.lower() in LOG_FORBIDDEN_WORDS:
                        problems.append(
                            f"{path.relative_to(root).as_posix()}:{i} 日志 schema 出现正文字段 {word}")
    return problems


def verify(root: Path, out: Path) -> int:
    if not out.is_dir():
        _say(f"错误：待校验目录不存在：{out}")
        return 2
    manifest = out / "MANIFEST.md"
    if not manifest.is_file():
        _say("错误：缺少 MANIFEST.md")
        return 1

    text = manifest.read_text(encoding="utf-8")
    rows = re.findall(r"^\|\s*([^|]+?)\s*\|\s*(\d+)\s*\|\s*([0-9a-f]{64})\s*\|$",
                      text, re.MULTILINE)
    if not rows:
        _say("错误：MANIFEST.md 里没有可解析的文件行")
        return 1

    errors: list[str] = []
    total = 0
    for rel, size_str, expect_hash in rows:
        rel = rel.strip()
        if rel in {"相对路径", "---"}:
            continue
        path = out / rel
        if not path.is_file():
            errors.append(f"缺文件：{rel}")
            continue
        data = path.read_bytes()
        total += len(data)
        if len(data) != int(size_str):
            errors.append(f"字节数不符：{rel}")
        if _sha256(data) != expect_hash:
            errors.append(f"哈希不符：{rel}")

        _ok, reason = _is_candidate(path)
        if not _ok:
            errors.append(f"排除项混入包内：{rel}（{reason}）")

    if total > MAX_TOTAL_BYTES:
        errors.append(f"总包超限：{total} 字节")
    for p in out.rglob("*"):
        if p.is_file() and any(_is_excluded_dir(x) for x in p.relative_to(out).parts[:-1]):
            errors.append(f"排除目录混入包内：{p.relative_to(out).as_posix()}")

    schema_problems = _check_log_schema(root)
    errors.extend(schema_problems)

    if errors:
        _say(f"校验失败（{len(errors)} 项）：")
        for e in errors[:40]:
            _say(f"  - {e}")
        return 1

    _say(f"校验通过：{len(rows)} 个文件哈希一致，共 {total} 字节，无排除项混入，日志字段合规")
    return 0


def main() -> int:
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(encoding="utf-8", errors="replace")

    parser = argparse.ArgumentParser(description="KeyFerry 便携源码包生成 / 校验")
    parser.add_argument("--out", help="输出目录；默认 dist/KeyFerry-portable-<版本>-<日期>")
    parser.add_argument("--verify", action="store_true", help="校验已有包而不重新生成")
    parser.add_argument("--version", default=VERSION, help="版本串，默认 v0.9")
    parser.add_argument("--force", action="store_true", help="允许覆盖已存在的输出目录")
    args = parser.parse_args()

    root = Path(__file__).resolve().parent.parent
    if not (root / "docs" / "协议规范.md").is_file():
        _say(f"错误：未找到 {root / 'docs' / '协议规范.md'}，工作区路径不对")
        return 2

    if args.out:
        out = Path(args.out).resolve()
    else:
        out = root / "dist" / f"KeyFerry-portable-{args.version}-{datetime.now():%Y%m%d}"

    if args.verify:
        return verify(root, out)
    if args.out:
        _say("提示：--verify 未指定，将按 --out 生成新包")
    return generate(root, out, args.version, args.force)


if __name__ == "__main__":
    sys.exit(main())
