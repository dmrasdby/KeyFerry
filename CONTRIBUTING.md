# 参与贡献

欢迎 issue 与 PR。中文交流即可。

## 先读契约

`docs/协议规范.md` 是固件、App、PC 脚本共同遵守的唯一契约。**任何涉及帧格式、UUID、命令字、事件码、端点、分区表的改动，先改契约，再改实现，并在 PR 里说明两端如何同步。**

## 本地构建

- 固件：ESP-IDF v5.5.6，纯 ASCII 工程路径；组件重拉后要重跑 `python patch_esp_tinyusb.py <工程目录>`。
- App：JDK 17 / Android SDK 35 / Gradle 8.7，`./gradlew :app:assembleDebug` 与 `./gradlew :app:testDebugUnitTest`。
- PC 脚本：Windows PowerShell；`pc/KF-COM.BAT`、`pc/KF-UFD.BAT`、`pc/KF-UFD.PS1` 与 App/固件内嵌字节一致，`.gitattributes` 已设为 `-text`，不要改换行符；其余 `.bat` / `.ps1` 保持 CRLF，含中文的 `.ps1` 保持 UTF-8 BOM。
- 工具：`python tools/make_portable.py --verify` 可校验源码快照的完整性与日志字段白名单。

## 红线

- 日志永不记录正文：字段只增白名单内的项，不新增 `text/content/payload/title/wifi_pass/token` 之类字段。
- 凭据不进仓库：`keystore.properties`、`*.jks`、密码、token 一律本地存放；示例命令用占位符，不写本机绝对路径或固定内网 IP。
- 不破坏以下技术约束：HID LED 位定义、ATT 分片 507 字节上限、MSC weak 回调、cfg_apply 的 static 缓冲、`--after watchdog-reset`、`Ctrl+Space` 为 toggle 等，详见源码注释与 `firmware/README.md`。

## PR 要求

1. 说明改了哪一端、是否触及契约。
2. 固件改动尽量附 host 单测或复现步骤；App 改动跑过 `testDebugUnitTest`。
3. 不引入新的二进制产物（APK、`.elf`、`.map`、exe）；构建产物走 Release。
4. 保持现有代码风格与中文注释习惯，注释写「为什么」，不写过程记录。
5. 新源码文件建议加 SPDX 标识：`// SPDX-License-Identifier: GPL-3.0-only`。

## 版本约定

App（`versionName` / `versionCode`）与固件（`KF_FW_VERSION`）主版本号保持同步（统一为同一个 `x.y`）；任一端有实质改动时两端一起递增，App 发版时更新 `CHANGELOG.md`。

## 许可证

贡献即表示你同意你的代码以 GPL-3.0-only 发布。不要提交与 GPLv3 不兼容的第三方代码。
