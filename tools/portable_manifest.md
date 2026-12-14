# 便携源码包：生成规则与回传核对

> 工具的完整规则实现在 `make_portable.py`；本文件是面向阅读者的说明。
> 协议层面的约束以 `docs/协议规范.md` §11 为准。

## 1. 这个包是干什么的

把本项目的**文档 + 文本源码**打包成离线源码快照
`dist/KeyFerry-portable-<版本>-<日期>/`，由用户**手动复制整个目录**查阅。
快照不参与运行时数据流，也不自动回流合并。

🔴 **这是离线旁路，不进入运行时数据流**：不经过 App、不经过 ESP32、
不做 App 内 SAF 同步、不做自动回流合并、不做 ESP32 源码盘。

## 2. 命令（Python 3，纯标准库）

```
python tools/make_portable.py
python tools/make_portable.py --verify
python tools/make_portable.py --force
```

命令统一写作 `python`；如本机 `python` 指向其他版本，请改用对应的 Python 3 解释器。

| 参数 | 作用 |
|---|---|
| `--out <目录>` | 指定输出目录，默认 `dist/KeyFerry-portable-v0.9-<YYYYMMDD>` |
| `--verify` | 校验已有包：重算 sha256、检查排除项、体积上限、日志字段白名单 |
| `--version <串>` | 版本串，默认 `v0.9` |
| `--force` | 允许覆盖已存在的输出目录（默认拒绝，防止误删回传的改动） |

退出码：`0` 成功 / `1` 校验失败或体积超限 / `2` 参数或路径错误。

## 3. 白名单（只收文本）

扩展名：`.md .c .h .kt .kts .gradle .toml .properties .xml .json .yml .yaml .csv .txt .py .sh .bat .pro .cmd .ps1 .cs`

文件名白名单（无扩展名或特殊名）：`CMakeLists.txt`、`gradlew`、`gradlew.bat`、
`Makefile`、`Dockerfile`、`.gitignore`、`requirements.txt`

收录源目录：`docs/`、`firmware/`、`app/`、`tools/`

## 4. 排除项

| 类别 | 内容 |
|---|---|
| 目录 | `build/ .gradle/ .git/ .idea/ .kotlin/ dist/ node_modules/ __pycache__/ .venv/ capture/ .cxx/ captures/` |
| 后缀 | `*.jks *.keystore *.bin *.elf *.apk *.aab *.jar *.class *.dex *.so *.o *.a *.log *.png *.jpg *.jpeg *.webp *.ico *.zip *.tar *.gz *.pdf *.lock *.iml` |
| 精确文件名 | `local.properties`、`sdkconfig`（生成物，含本机路径）、`sdkconfig.old`、`gradle-wrapper.jar`、`keystore.properties`、`.DS_Store`、`Thumbs.db` |
| 凭据线索 | 文件名含 `secret_ / password / credential / keystore / wifi_pass`；配置类文件里形如 `pass/token/key = 明文值` 的赋值 |

⚠️ **一个刻意的取舍**：凭据检查**只按文件名 + 配置类文件的赋值行**判断，
不按 Markdown 正文关键词判断。因为 `docs/协议规范.md` 里正常写着
`wifi_pass`、`token` 这些**字段名说明**，若按内容一刀切会把契约文档误排除。

体积上限：**单文件 ≤1MB、总包 ≤5MB**。超限明确报错并列出文件，不静默截断。

## 5. 产物结构

```
dist/KeyFerry-portable-v0.9-<YYYYMMDD>/
├─ 项目说明.md       离线快照的阅读入口：目标、约束、目录地图、红线、回传步骤
├─ MANIFEST.md       版本、时间、文件清单（相对路径 + 字节数 + sha256）
├─ EXPORT-LOG.md     只记时间/版本/文件数/总字节数/排除项数量
├─ docs/             两份文档
├─ firmware/         固件文本源码与构建配置
├─ app/              Kotlin/Compose 文本源码与构建配置
└─ tools/            本工具与这份说明
```

相对路径统一用 `/` 分隔（不混 Windows 反斜杠），按路径排序。
`EXPORT-LOG.md` **不含任何源码内容**——与运行时日志遵守同一条「不记正文」红线。

## 6. 离线快照用法

1. 手动复制整个目录到需要查阅的环境（App 不参与）
2. 先读 `项目说明.md`
3. **离线快照只做阅读与编辑，不做编译**：`idf.py build` 与 `:app:assembleDebug`
   需要 Android SDK / ESP-IDF 环境，在开发机上执行
4. 可以改 `.kt` / `.c` / `.md`；改字段前先看 `docs/协议规范.md`

## 7. 回传闭环（不自动合并）

1. 改完把**整个目录**复制回生成快照的机器
2. 对照 `MANIFEST.md` 的 sha256 逐项列出差异
3. **由人决定取舍**，工具不做三方合并、不覆盖已有改动
4. 定稿后重新运行 `tools/make_portable.py` 生成新快照

`--force` 会删除并重建输出目录，所以回传的目录不要放在默认 `dist/` 路径下让工具覆盖。

## 8. `--verify` 额外做的静态检查

扫描 `firmware/main/logbuf.c|h` 与 App 的 `Logger.kt` / `LogEntry.kt`，
断言日志构造里没有 `text / content / payload / title / wifi_pass / token`
这类**正文字段名**。这是对「日志永不记录正文」红线的机器保障。

其余检查：每个收录文件哈希与 MANIFEST 一致、字节数一致、
没有排除项混入包内、总包不超 5MB。任一项失败打印明确中文错误并返回 1。
