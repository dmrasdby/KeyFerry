# KeyFerry Android App

原生 **Kotlin + Jetpack Compose + Material 3**，单 Activity，只出安卓。
契约见 [docs/协议规范.md](../docs/协议规范.md)，输入方式适配见 [docs/输入模式系统适配.md](../docs/输入模式系统适配.md)。

输入方式共五种（代码 `InputMethod.kt` 的 5 个枚举）：2 种脚本模式
（**脚本串口 SCRIPT / 脚本 U 盘 UDISK**）+ 3 种直接输入（**GBK / UNICODE / VUC**），默认脚本串口。
直接输入模板 `W400|{payload_direct}`，设备侧只负责把 App 编码好的 ASCII 指令流
逐字敲进电脑；脚本模式由电脑端脚本接收（串口走 `KF-COM.BAT`，U 盘走 `KF-UFD.BAT`）。
不提供独立 U 盘开关；脚本 U 盘模式由输入方式联动 USB 模式。
默认按键间隔 5ms。

## 构建

### 前置条件

| 项 | 版本 |
|---|---|
| JDK | 17 |
| Android SDK | compileSdk / targetSdk 35 |
| AGP | 8.6.1 |
| Gradle | 8.7 |
| Kotlin | 2.0.20 |
| Compose BOM | 2024.12.01 → material3 1.3.x |
| KSP | 2.0.20-1.0.25 |
| minSdk | 29（Android 10） |

工具链：Temurin JDK 17（`<jdk17-path>`）、Android SDK 35（platform +
build-tools 35.0.0 + platform-tools，`<android-sdk>`）、Gradle 8.7。

`gradle/wrapper/gradle-wrapper.jar` 已随仓库提供，另有 `gradlew` / `gradlew.bat`。
若 wrapper 缺失，可用 Android Studio 打开工程自动补齐，或在装有 Gradle 的机器上
执行 `gradle wrapper --gradle-version 8.7`。

构建命令：

```
.\gradlew :app:assembleDebug
.\gradlew :app:assembleRelease
.\gradlew :app:testDebugUnitTest
```

### 构建产物

| 变体 | 说明 |
|---|---|
| `assembleRelease` | release 经 R8 收缩（混淆 + 删死代码），对外分发用 |
| `assembleDebug` | 未收缩，崩溃栈可读，排查用 |

`release` 开启 `isMinifyEnabled=true`（混淆 + 删死代码）并只保留 v2/v3 签名；
`isShrinkResources=false`（资源条目少，收益很小）。
`app/proguard-rules.pro` 里有 4 组 keep：ViewRootForTest 伴生对象、
`boolean all(Function1)`、ServiceLoader SPI、androidx.startup —— 它们是
R8 删代码后不闪退的必要条件，改动前请完整通读该文件。

🔴 **这不是「加密」**：APK 必须能被 ART 执行，dex 一定可读。
能做到的是提高逆向成本（类名/方法名混淆、删死代码、去掉调试信息），
做不到防止有决心的人反编译。要更强只能上商业壳（DexGuard / 梆梆之类）。

🔴 **签名**：`keystore.properties` 与 release keystore（`<path/to>/release.jks`）
都不进仓库。签名配置优先读根目录的 `keystore.properties`；该文件不存在时
`assembleRelease` 仍可构建，但产物为未签名 APK，需自行签名。
**keystore 丢失后无法用同一签名升级已装的 App**（只能卸载重装）。

🔴 **release 的 lint 阻断是关的**（`checkReleaseBuilds = false`）：
离线构建时若 `lint-gradle` 不在 Gradle 缓存中，`assembleRelease` 会在
`lintVitalAnalyzeRelease` 失败（`No cached version ... for offline mode`）。
关闭该项不影响编译、打包和 R8，只是少了静态检查；依赖可解析时可改回 true。

### host 单测

`:app:testDebugUnitTest` 在 host 上跑 JVM 单测，共 62 个，覆盖帧构建与契约边界、
JSONL 字符串转义、日志字段白名单、直接输入编码等；不依赖设备或 Android 运行时。

### 构建注意事项

1. **AGP 8.6.1 拒绝中文路径** → 构建目录放在纯 ASCII 路径
   （`<ascii-build-dir>`），并在 `gradle.properties` 加 `android.overridePathCheck=true`。
2. Compose BOM 2024.12.01 里 `weight` 是 `RowScope`/`ColumnScope` 成员扩展，
   **显式 `import androidx.compose.foundation.layout.weight` 会解析到 internal
   属性导致编译失败** → `AppNav.kt` / `LogScreen.kt` 不要引入该 import。
3. `google()` 仓库经本机 HTTP 代理会 SSL 握手失败 →
   构建时移除 `HTTP_PROXY/HTTPS_PROXY/ALL_PROXY` 环境变量走直连。

## 版本取舍：为什么不用 TopAppBar

Compose BOM 2024.12.01 对应 material3 1.3.x，`TopAppBar` 仍带
`@ExperimentalMaterial3Api`（该注解到 1.5.0 才移除）。为满足「只用稳定 API」，
本项目**不用 `Scaffold` / `TopAppBar`、不写任何 `@OptIn`**，
改用 `Surface + Row + Text` 自建顶栏，整体 `Column + Box(weight=1f) + 自绘药丸导航（GlassPillNav）`。
Material 3 Expressive 风格通过动态取色、大圆角形状与强调形状表达。

## 界面与交互

| 项 | 落地 |
|---|---|
| 应用名 | 只留 `KeyFerry`，去掉「摆渡键盘」四字（`aapt badging` 可确认） |
| 底部导航 | **药丸形液态玻璃悬浮栏**：半透明渐变底 + 顶部高光细描边 + 柔和投影；选中态是一块连续滑动的底板 |
| 设置分级 | 一级有 7 个入口（外观 / 设备 / 输入 / 录入脚本 / 备份与恢复 / 诊断 / 关于），点进去才是详情；日志不占底部 Tab |
| 动画 | 页面切换方向一致（右进左退，退出 190ms < 进入 300ms）；按钮按下缩 0.96 弹簧回弹；首次进入主角先到、其余跟进；滑块弹簧 380/0.82；系统「减少动态效果」开启时全部 `snap`/`tween(0)` 直接到位 |
| 状态栏 | **edge-to-edge**：状态栏/导航栏透明，内容用 `statusBarsPadding` / `navigationBarsPadding` 避开 |
| 应用图标 | 「渡舟·光条」：舟形玻璃弧线 + 三道由短到长的光条。adaptive icon 的 foreground 用该图位图（5 档 108dp 画布），monochrome 重绘为渡舟镂空描边，前景内容占画布 44%（= 安全区 72/108 的 66%）；PNG 兜底与 adaptive 视觉一致 |
| 分享直达 | 无界面 `ShareReceiveActivity`（透明主题、excludeFromRecents、noHistory），注册 `ACTION_SEND` + `ACTION_PROCESS_TEXT`；收到文本立刻交给前台服务后台发送并消失，不跳转主界面 |

**分享链路细节**：`ShareSender` 校验长度、用 SharedPreferences 持久化递增序号、
组帧后经 `BleTransport.sendText` 发送，2 秒 READY 超时；文本不落盘、不进日志、不写通知。
前台服务 `BleForegroundService` 持有协程并发 Toast/通知提示结果（只报状态不报正文）。
🔴 权限未授予时 `startForegroundService` 会抛异常，由 try-catch 兜住，分享面板不会崩。

### 功能边界

**能安装 ≠ 全功能可测**。当前 UI、契约类、Room、DataStore、
`DirectTypist` / `VucEncoder` / `InputMethod` / `Frame` / `Transport` 都是真实现：

| 部分 | 状态 |
|---|---|
| 三页 UI（连接、日志并入设置）/ 药丸玻璃导航 / 动画 / 权限引导 / 前台服务 / 日志红线 | ✅ 可用 |
| 分享直达后台发送入口 | ✅ 真接 `ShareSender` → `Transport.sendText` → READY 确认 |
| HomeScreen 点「发送」 | ✅ 真调 `Transport.sendText` |
| 设置写入 DataStore、日志接 Room + 导出/清空、常用文本接 Room | ✅ 已接线 |
| **端到端「发送文字到电脑」** | ✅ 已跑通（一台 Android 13 / SDK 33 设备 + Windows 主机）。BLE 配对/MTU/中文摆渡/CapsLock 补偿全部通过 |

⇒ App 侧链路已贯通；Android 14+ 前台服务限制与 100–300 次/天 长期稳定性尚未验证。

## 权限

| 权限 | 用途 |
|---|---|
| `BLUETOOTH_SCAN`（`neverForLocation`） | Android 12+ 扫描 BLE 设备 |
| `BLUETOOTH_CONNECT` | Android 12+ 连接 GATT |
| `ACCESS_FINE_LOCATION`（`maxSdkVersion=30`） | Android 11 及以下扫描回退 |
| `FOREGROUND_SERVICE` + `FOREGROUND_SERVICE_CONNECTED_DEVICE` | Android 14+ 前台服务保活 |
| `POST_NOTIFICATIONS` | 前台服务通知 |
| `RECEIVE_BOOT_COMPLETED` | 开机后重排自动备份闹钟 |
| `INTERNET` | WebDAV 备份（可选）与局域网固件维护 |
| `ACCESS_NETWORK_STATE`（AndroidManifest.xml:16） | 判断网络连通性 |
| `ACCESS_WIFI_STATE`（AndroidManifest.xml:17） | 读取 WiFi 连接状态 |
| `CHANGE_WIFI_STATE`（AndroidManifest.xml:18） | 配网时切换 WiFi 状态 |

`networkSecurityConfig`（`res/xml/network_security_config.xml`）允许明文，
仅用于用户在设置里显式配置的 WebDAV 地址或局域网固件维护；BLE 主链路不依赖网络。
权限被拒时显示可操作引导页（事件码 8000/8001），不静默失败。

## 备份与恢复

设置页「备份与恢复」入口覆盖**设置 + 常用文本**，不含日志、本机备份密码与自动备份运行记录。

- **密码**：必填，至少 6 位并保存在本机；新备份始终使用 AES-256-GCM 加密（PBKDF2 派生密钥）。
  恢复旧版明文备份时按文件头（无 `KFB1` 魔数）直接兼容，无需密码。
  备份密码请在恢复时输入；忘记后加密文件无法恢复。
- **本地备份**：在页面内填文件名，直接写入系统「下载」目录（MediaStore.Downloads），
  不弹系统重命名框，避免输入法遮挡。
- **WebDAV**：填目录地址，程序自动在该目录下创建 `keyferry` 文件夹并上传；
  支持滚动保留 7 / 15 / 30 份（默认 7）。URL、用户名、密码保存在本机设置；
  使用 Basic Auth，http 会明文传输账号密码，建议用 https。
- **自动备份**：关闭 / 每 4 / 8 / 24 / 48 小时（默认 24 小时）。
  使用 AlarmManager 单次闹钟，执行后按周期重排；开机与 App 回前台时补排/补跑。
  `AutoBackup` 有全局互斥与 10 秒短时去重，`BackupRunner` 全局互斥，避免前台补跑与闹钟同时上传；
  空白或不足 6 位的备份密码在所有入口都会被拒绝。
- **恢复**：从本地文件或 WebDAV 备份列表中选择；加密备份要求输入备份密码（不是 WebDAV 密码），
  旧版明文备份直接恢复。恢复会覆盖当前设置与常用文本，不能撤销；成功与失败都会弹 Toast 提示。
- 备份密码框的眼睛按钮仅在首次输入且尚未保存时出现；保存后隐藏并保持掩码。
- 🔴 备份包含 WiFi / WebDAV 凭据，请使用强备份密码并妥善保管文件与密码。

## 目录地图

| 路径 | 职责 |
|---|---|
| `transport/Frame.kt` | 7 字节小端内容帧（仅 BLE 使用） |
| `transport/Transport.kt` | BLE 链路统一接口（`Kind` 仅 `BLE`） |
| `transport/BleTransport.kt` | 原生 BluetoothGatt，UUID 与契约 §2 一致 |
| `transport/LinkManager.kt` | BLE 单链路管理；已配对直连失败时自动降级为强制扫描 |
| `encode/DirectTypist.kt` | 直接输入：文本 → 键序指令流（GBK / VUC / UNICODE） |
| `data/` | Room（Preset / LogEntry）+ DataStore 设置 |
| `log/` | Logger / EventCodes / LogExporter |
| `ui/` | M3 主题、三页、状态卡、设置行、常用文本条 |
| `service/` | connectedDevice 前台服务 |

## 红线

- **日志永不记录正文，且不提供正文开关**：`LogEntry` 字段只有
  `ts/lv/code/link/seq/len/ms/a1/a2`；`LogSchemaTest` 反射断言字段名集合与
  `Logger.append` 参数名集合，`LogExporter` 输出不含禁词
- `wifi_pass` / `token` 不进日志、不持久化明文密码
- 读剪贴板**只在用户点按钮时**（Android 10+ 禁止后台读）
- 链路**仅 BLE**（连接入口在首页状态卡），无 ESP32 AP
- App **不参与便携源码包同步**，便携源码包由使用者自行复制到设备侧

## 与固件的一致性

UUID、内容帧、STATUS/CFG/CMD 字段、事件码数值、错误码、键序模板、
五个 HTTP 端点（`/api/text`、`/api/status`、`/api/log`、`/api/config`、`/api/ota`）、
分区表全部以 `../docs/协议规范.md` 为准。
**改字段先改契约，再同步固件与 App 两端。**
