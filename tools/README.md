# tools/ — KeyFerry 便携源码包工具

## 用途

把项目的文档与文本源码打包成 `dist/` 下的离线源码快照，供用户**手动复制查阅**。
这是离线旁路，**不进入运行时数据流**、不经过 App、不经过 ESP32。

规则细节见 [portable_manifest.md](portable_manifest.md)，协议约束见
[协议规范.md](../docs/协议规范.md) §11。

## 环境

- 纯 Python 3 标准库，零第三方依赖，Windows / Linux 都能跑
- 命令统一写作 `python`；如本机 `python` 指向其他版本，请改用对应的 Python 3 解释器

## 命令

```
python tools/make_portable.py
python tools/make_portable.py --verify
python tools/make_portable.py --force
```

| 参数 | 作用 |
|---|---|
| `--out <目录>` | 输出目录，默认 `dist/KeyFerry-portable-v0.9-<YYYYMMDD>` |
| `--verify` | 校验已有包（哈希 / 排除项 / 体积 / 日志字段），不重新生成 |
| `--version <串>` | 版本串，默认 `v0.9` |
| `--force` | 允许覆盖已存在的输出目录，默认拒绝 |

退出码：`0` 成功 / `1` 校验失败或体积超限 / `2` 参数或路径错误。

## 语法自检

```
python -m py_compile tools/make_portable.py
python tools/make_portable.py --help
```

## 产物

`dist/KeyFerry-portable-v0.9-<日期>/`：`项目说明.md`（离线快照阅读入口）、
`MANIFEST.md`（相对路径 + 字节数 + sha256）、`EXPORT-LOG.md`（仅元数据）、
以及 `docs/ firmware/ app/ tools/` 的文本源码。

**红线**：`EXPORT-LOG.md` 与运行时日志一样，**永不记录正文**；
包内不得出现构建产物、凭据、`sdkconfig` 生成物、二进制文件。
`--verify` 会对这几项做机器检查。
