# KeyFerry · 摆渡键盘

<p align="center">
  <img src="assets/logo.png" alt="KeyFerry" width="160">
</p>

An ESP32-S3 that types your phone's text into air-gapped Windows PCs over USB HID — no network, no drivers.

## 项目说明

目标场景：在不能连接外网的 Windows 电脑中，用 ESP32-S3 作为 USB HID 键盘，手机 App 经 BLE 把文字交给设备，设备把内容逐字敲入目标机输入框，实现快速录入，全程不依赖网络与目标机侧的软件。

作者能力有限，固件、Android App、PC 脚本及文档的大部分内容由 AI 辅助完成；代码与契约文档之间存在已知不一致，见「已知限制」。项目按 GPL-3.0-only 发布，部署前请阅读「安全模型」。

## 工作原理

```
手机 App ──BLE (NimBLE GATT)──> ESP32-S3 ──USB HID──> Windows
```

设备枚举为免驱 HID 键盘（可复合 CDC / MSC），没有物理按键，键序触发由 App 发的 `{"c":"go"}` 命令完成。App 首页共五种输入方式，顺序为 **脚本串口（默认）/ 脚本U盘 / GBK 简体 / Unicode / VUC 拼音**。三种直接输入方式在 App 侧把非 ASCII 字符编码成键序指令流，固件统一按模板 `W400|{payload_direct}` 执行；键序语法为 `|` 分隔的动作序列，`W<n>` 表示等待毫秒，支持组合键与 `{Ctrl+A}` / `{Enter}` / `{F5}` 等特殊键令牌。

中文不经过剪贴板摆渡：

| 方式 | 编码 | 目标机前提 |
|---|---|---|
| GBK 简体 | Alt + 小键盘十进制码，按系统代码页 936 解释 | 英文输入法、NumLock 开、数字小键盘、目标控件支持 Alt 码 |
| VUC | 微软拼音 `vuc` + 4 位十六进制码点 + 空格 | 微软拼音中文态、全拼、V 模式；仅 BMP 字符 |
| UNICODE | Alt + 十进制 Unicode 码点 | 仅 RichEdit 3.0+ 控件（Word / 写字板），多数自绘控件不解析 |

另有两种整段快贴模式：脚本串口（CDC，`pc/KF-COM.BAT`）与脚本 U 盘（MSC，`pc/KF-UFD.BAT` + `KF-UFD.PS1`），由 PC 端脚本把文本写剪贴板再 `Ctrl+V`，特殊键段由 PC 或设备侧直发。属实验性功能。

## 系统组成

| 路径 | 内容 |
|---|---|
| `firmware/` | ESP-IDF v5.5.6 固件：NimBLE GATT、HID 键序引擎、CDC/MSC、OTA、NVS 配置、日志 |
| `app/` | Android App：Kotlin 2.0.20 + Jetpack Compose（BOM 2024.12.01）/ Material 3，单 Activity |
| `pc/` | Windows 脚本：`KF-COM.BAT`、`KF-UFD.BAT` + `KF-UFD.PS1`、`kf_flash_lan.py` |
| `docs/` | [协议规范.md](docs/协议规范.md)（三端唯一契约）、[输入模式系统适配.md](docs/输入模式系统适配.md) |
| `tools/` | 离线源码快照打包与 `--verify` 校验（纯标准库，不参与运行时） |
| `firmware/test/host/` | 纯 C host 单测，不需要 ESP-IDF |
| `firmware/prebuilt/` | 可直接烧录的 `.bin` |

契约覆盖帧格式、UUID、命令字、事件码、HTTP 端点、分区表与日志 schema；改协议先改契约，再改两端实现。

## 协议与实现要点

- 内容帧：小端 7 字节头 + 载荷。`seq` u32 @0（须严格大于上次成功值）、`len` u16 @4、`mode` u8 @6（bit7 = 分片未完），`payload` @7。BLE 单特征写上限 507 字节（MTU 517 − 3 ATT 头 − 7 帧头），分片同 `seq`、按序发送，片间建议 ≥25ms，按 UTF-8 字符边界切分。
- GATT：服务 UUID 基址 `4B464552-xxxx-1000-8000-00805F9B34FB`，8 个特征 `TEXT`(0001,Write) / `MACRO`(0002) / `CMD`(0003) / `STATUS`(0004,Read+Notify) / `CFG`(0005) / `WIFI`(0006) / `LOG`(0007,Notify) / `OTA`(0008)；2M PHY、DLE 251、MTU 517。
- 命令字：`go`（仅 READY 态）、`cancel`、`clear_clip`、`mouse`、`set`/`get_cfg`、`ota_begin`/`ota_data`/`ota_commit`/`ota_rollback`、`log_since`、`bootloader`、`ota_lan`；访问密钥相关 `auth`/`setkey`/`delkey`。
- 日志：JSONL 字段白名单 `ts/lv/code/link/seq/len/ms/a1/a2`，永不记录正文，也不提供正文开关；`wifi_pass`、`token` 不回读、不打印。App 单测与 `tools/make_portable.py --verify` 对该约束做静态断言。
- HTTP：`POST /api/text`、`GET /api/status`、`GET /api/log?since=`、`POST /api/config`、`POST /api/ota`，业务端点要求 `Authorization: Bearer <token>`；`/api/ota` 依赖 `X-KF-Flash: keyferry-ota` 请求头与维护/常连模式条件，不校验 token（token 不可回读）。
- 分区表（16MB Flash）：`nvs` 0x9000、`otadata` 0xf000、`phy_init` 0x11000、`ota_0` 0x20000 (4MB)、`ota_1` 0x420000 (4MB)、`macro` 0x820000 (1MB)、`logs` 0x920000 (256KB)。改分区表须整片 USB 烧录，OTA 无法更新分区表。
- `sdkconfig.defaults`：`CONFIG_IDF_TARGET=esp32s3`、NimBLE、CDC/MSC、`CONFIG_TINYUSB_HID_COUNT=1`、`BT_NIMBLE_ATT_PREFERRED_MTU=517`、16MB Flash、Octal PSRAM、自定义分区表。USB-OTG 与 USB-Serial-JTAG 共用内部 PHY，console 固定走 UART0；GPIO33–37 被 Octal PSRAM 占用。
- `pc/KF-COM.BAT` 通过 `VID_303A` 定位 COM 口，115200 / None / 8 / One，`DtrEnable`/`RtsEnable`，发 `KF_READY` 后循环读 `KF_TXT <字节数> <seq>` → 剪贴板 → `Ctrl+V` → `KF_ACK <seq>`。`pc/KF-UFD.PS1` 以原始扇区读 `\\.\X:` 绕过 FAT 缓存，解析 `{特殊键}` 后分段粘贴/直发。

## 构建与运行

硬件：ESP32-S3-WROOM-1-N16R8（16MB Flash / 8MB Octal PSRAM）或同等配置。必须接标 `USB` 的 native OTG 口（GPIO19/20），标 `COM`/`UART` 的是串口桥；需使用数据线。WS2812 状态灯已实现（App 外观中可调亮度）；矩阵键盘、EC11 旋钮目前只有硬件规划，固件未实现。

固件（工程路径须为纯 ASCII）：

```bash
python patch_esp_tinyusb.py <工程目录>   # 组件重拉后必须重跑：把 3 个 MSC 回调改为 weak
idf.py set-target esp32s3
idf.py build
```

组件依赖：`espressif/esp_tinyusb >=2.2.1,<3.0.0`；CMake `REQUIRES` 含 bt、nvs_flash、esp_wifi、esp_netif、esp_http_server、esp_partition、app_update、esp_driver_rmt、json 等。烧录用 esptool，`--after watchdog-reset`（USB-Serial-JTAG 上 `hard_reset` 拉的是 DTR/GPIO0，会停在下载模式）。命令与一键脚本见 [firmware/README.md](firmware/README.md)。

App（JDK 17、Android SDK 35、Gradle 8.7、AGP 8.6.1、compileSdk/targetSdk 35、minSdk 29）：

```bash
./gradlew :app:assembleDebug
./gradlew :app:testDebugUnitTest
```

release 启用 R8（`isMinifyEnabled=true`，`isShrinkResources=false`，v2/v3 签名），签名配置从仓库外的 `keystore.properties` 读取；缺失时 `assembleRelease` 仍可构建，但产物为未签名 APK，需自行签名。`proguard-rules.pro` 中有 4 组 keep 规则，勿删。详见 [app/README.md](app/README.md)。

PC 脚本：Windows PowerShell，双击 `pc/KF-COM.BAT` 或 `pc/KF-UFD.BAT`（串口脚本也可在 App「设置 → 录入脚本」中逐字敲进电脑记事本生成）。`KF-COM.BAT` 为纯 ASCII，ANSI 与 UTF-8 保存均可运行；同一串口只能开一个实例。

## 备份与恢复

设置页「备份与恢复」可把设置与常用文本备份到系统下载目录或 WebDAV，包含 WiFi / WebDAV 凭据，但**不含日志、本机备份密码和自动备份运行记录**。备份密码必填（至少 6 位，保存在本机），备份文件始终使用 AES-256-GCM 加密；备份密码框的眼睛按钮只在首次输入且尚未保存时出现。WebDAV 填目录地址，自动在该目录下创建 `keyferry` 文件夹上传，支持滚动保留 7 / 15 / 30 份（默认 7）；自动备份档位为关闭 / 每 4 / 8 / 24 / 48 小时（默认每 24 小时）。恢复时可选择本地文件或从网盘备份列表中选择，详见 [app/README.md](app/README.md)。

## 安全模型

- BLE 配对为 Just Works（`sm_io_cap=BLE_HS_IO_NO_INPUT_OUTPUT`、`sm_mitm=0`、`sm_bonding=0`），链路不加密，近场可旁听；不调用 `ble_sm_configure_static_passkey()` 与 `ble_gap_security_initiate()`。
- 8 个 GATT 特征中 6 个可写，STATUS / LOG 为只读 + Notify；维护类命令（`bootloader`、`ota_lan` 等）目前无写权限分级；不要在不可信环境使用。
- App 可设置访问密钥（`ctrl_key` 存 NVS，命令 `auth`/`setkey`/`delkey`）；HTTP 业务端点要求 Bearer token，token 由设备生成、不回读也不下发到 App。
- Android 权限：`BLUETOOTH_SCAN`（neverForLocation）、`BLUETOOTH_CONNECT`、`ACCESS_FINE_LOCATION`（maxSdk 30）、`FOREGROUND_SERVICE` + `FOREGROUND_SERVICE_CONNECTED_DEVICE`、`POST_NOTIFICATIONS`、`RECEIVE_BOOT_COMPLETED`（开机后重排自动备份闹钟）、`INTERNET`、`ACCESS_NETWORK_STATE`、`ACCESS_WIFI_STATE`、`CHANGE_WIFI_STATE`。明文流量放行仅用于用户显式配置的 WebDAV 地址或局域网固件维护；录入链路本身不走网络。
- 安全问题走 [SECURITY.md](SECURITY.md) 的私有通道，不在公开 issue 贴细节。

## 已知限制

- 契约与实现存在少量历史漂移：个别命令字、事件码及历史档位说明尚未完全对齐；以当前源码与 `docs/协议规范.md` 为准。
- `Ctrl+Space` 为 toggle 且固件读不到 IME 状态；空格与末尾字符偶发丢失；`key_delay` 当前默认 5ms。
- MSC 镜像重写无并发保护；STATUS 的 `err`/`rssi`/`uptime_ms` 恒为 0；`ota_mark_valid()` 因未开 rollback 而是死代码。
- host 单测未完整跑过；Android 14+ 前台服务行为与 100–300 次/天 的长期稳定性未真机验证。
- 脚本模式（CDC / MSC）为实验性，需 PC 脚本配合。更多条目见 `firmware/README.md`。

## 参与

变更协议前先改契约；提 issue 请附复现步骤与环境。构建注意事项、日志红线与技术约束见 [CONTRIBUTING.md](CONTRIBUTING.md)，变更记录见 [CHANGELOG.md](CHANGELOG.md)。

## 许可证

GPL-3.0-only，全文见 [LICENSE](LICENSE)。分发二进制（APK、固件 `.bin`）须按 GPLv3 提供对应源码（本仓库已含构建脚本、分区表与组件补丁脚本），衍生作品须整体以相同许可证开源；本项目无固件签名校验，用户可自行烧录修改版，满足安装信息要求。ESP-IDF 与 `espressif/esp_tinyusb` 为 Apache-2.0，与 GPLv3 兼容。

Copyright (C) 2026 KeyFerry contributors
