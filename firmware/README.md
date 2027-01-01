# KeyFerry 固件（ESP32-S3-WROOM-1-N16R8）

插到电脑 USB 口，电脑多出一个**HID 键盘 + 鼠标**，并按配置叠加 **CDC 串口**或 **MSC 只读 U 盘**
（两套配置互斥，默认 HID+CDC，写 `usb_mode` 并重启才切成 HID+MSC，不会同时出现）；手机通过 BLE
把文字发过来，设备用键盘把文字逐字敲进电脑当前光标处。脚本串口（CDC）/ 脚本 U 盘（MSC）
模式由电脑端脚本接收，实现整段快贴，属实验性功能。

- 契约：[docs/协议规范.md](../docs/协议规范.md)
- 设计：[docs/输入模式系统适配.md](../docs/输入模式系统适配.md)

```
手机 App ──BLE──> ESP32-S3 ──USB（HID 键盘 + 鼠标，互斥叠加 CDC 或 MSC）──> 电脑（免驱）
```

---

## 一、当前状态

| 项 | 状态 |
|---|---|
| 固件 | 1,073,712 字节（`0x106230`），app 分区余量 74% |
| 工具链 | ESP-IDF v5.5.6（路径由 `IDF_PATH` 指定）；组件 `esp_tinyusb 2.4.0` / `tinyusb 0.21.0~6` |
| USB 复合设备 | ✅ 两套互斥配置：HID 键盘+鼠标 + CDC 串口（默认）／HID 键盘+鼠标 + MSC 只读盘（`usb_mode` 切换并重启），无感叹号 |
| BLE 配对 | ✅ **Just Works**（无配对码、不绑定） |
| 直接输入（ASCII） | ✅ **CapsLock 开/关大小写都正确**（LED 解析按 `report_id` 分支） |
| 脚本模式（中文快贴） | ✅ 串口 / U 盘脚本把整段文本送剪贴板再粘贴，特殊键由设备 HID 直发 |
| 免按键烧录 | ✅ 开机常连局域网，`kf_flash_auto.py` 一条命令 12-17 秒（视网段而定）完成 |
| WiFi 断线重连 | ✅ 1s→2s→…→60s 指数退避 |
| host 单测 | 本机尚未跑过（缺 C 编译器），命令见 §九 |

### 关键实现约束

- `tud_hid_set_report_cb` 必须按 `report_id` 分支：带 OUT 端点时 `buffer[0]` 是
  **Report ID**，LED 位在 `buffer[1]`。取错字节会让 CapsLock 补偿恒为 false。
- `kf_bootloader_clear_pending()` 必须在 `cfg_init()` 之后调用：它内部要
  `nvs_open()`，提前调用会清不掉 RTC 标志，导致每次复位都回下载模式。
- WiFi 断线必须指数退避重连；`s_ota_mode` 用 60s 定时器 + 完成即关，
  否则维护窗口等于永久开放刷固件。
- 日志不能同步擦 flash（4KB/次会冻结 `tud_task` 数十毫秒），只留 PSRAM 环。
- `ota_ap`（热点烧录）已移除：固定公开密码 + 零鉴权，且直接 `esp_wifi_init`
  不复用，与开机常连冲突；局域网方案（PC 不切网）完全覆盖该用途。
- mDNS 已移除：主动向局域网广播设备名 + 固件版本是净负面；STATUS 已上报 IP，
  PC 工具靠该字段拿地址。移除省约 20KB flash + 4KB 任务栈。

> ⚠️ **已知限制**：中文输入法下空格可能被当作「上屏 / 候选确认」而丢失。
> 当前键序模板不含 `Ctrl+Space`（设备发出的切换无效）；根治需目标机加英文键盘布局。

---

## 二、硬件与接线

### 🔴 认丝印，不认左右

官方 DevKitC-1 是两个 Micro-USB 口，第三方克隆板多为两个 Type-C。
**必须插标 `USB` 的 native OTG 口**（GPIO19=D− / GPIO20=D+）。
插到 `COM`/`UART` 口只会多一个串口桥，永远不枚举成 HID/MSC。

### 🔴 线必须是数据线

只供电的充电线不会枚举设备，现象是「板子电源灯亮，但电脑里完全没有设备」，
比插错口更难发现。数据线正常时枚举为 `VID_303A&PID_1001`。

### 为什么 console 走 UART0

USB-OTG 与 USB-Serial-JTAG **共用同一个内部 USB PHY**，同时只能一个工作。
`sdkconfig.defaults` 已关 `CONFIG_TINYUSB_CDC_ENABLED`、`CONFIG_ESP_CONSOLE_USB_*`。
Arduino 环境还需关 `USB CDC On Boot`。

---

## 三、构建与烧录

### 构建

```bash
idf.py set-target esp32s3
idf.py build
```

`firmware/build-and-flash.ps1`（PowerShell 7）负责配 PATH、复制到纯 ASCII
构建目录、跑组件补丁、回写 `prebuilt/`。工具链路径由 `IDF_PATH` /
`IDF_TOOLS_PATH` / `IDF_PYTHON_ENV_PATH` 提供，构建目录由 `KF_ASCII_BUILD_DIR` 提供。

🔴 **构建必须在纯 ASCII 目录**（`<ascii-build-dir>`）：AGP / CMake 都拒绝中文路径。

### 烧录方式（按推荐度排序）

| 方式 | 速度 | 需按键 | 断网 | 说明 |
|---|---|---|---|---|
| **① 局域网自动发现** ⭐⭐ | 1MB / 12-13 秒 | **否** | **否** | **日常首选，全自动** |
| ② 局域网（BLE 下发凭据） | 1MB / 12-13 秒 | 否 | 否 | 首次配网用 |
| ③ USB（手动 BOOT+RST） | 1MB / 10 秒 | 是 | 否 | 兜底，最稳 |
| ④ USB（远程进下载模式） | 1MB / 10 秒 | 否 | 否 | 可用但不稳 |
| ~~⑤ 设备热点 AP~~ | — | — | — | **已移除** |
| ⑥ BLE OTA | 1MB / **524 秒** | 否 | 否 | 最后手段 |

#### ① 局域网自动发现烧录（推荐，完全不用碰设备）

```bash
python firmware/tools/kf_flash_auto.py
```

自动扫本机所在网段 → 找到设备 → `POST /api/ota` → 等设备重启上线。
**不用按键、不用连 BLE、不用指定 IP。** 典型耗时 12-13 秒。

识别设备的特征（两个同时成立）：
- `GET /api/status` → **401**（业务端点要 Bearer token）
- `GET /api/ota` → **405**（只接受 POST）

🔴 判定必须同时用 401 + 405；只认 HTTP 200 会漏掉设备（业务端点要求 Bearer token）。

#### ② 局域网烧录（BLE 下发凭据，首次配网用）

```bash
python firmware/tools/kf_ota_lan.py
```

从 Windows 已保存的 Wi-Fi profile 读凭据（不打印）→ BLE 下发
`{"c":"ota_lan","ssid":...,"pass":...}` → 设备连同一局域网 → 从 STATUS 的 `ip`
字段取地址 → `POST http://<ip>/api/ota`。

**PC 全程不需要切 Wi-Fi**，不会断掉任何现有连接。

#### 🔴 免按键烧录的基础：开机常连局域网

`app_main` 开机就调 `wifi_sta_start_always_on()`：
- 用 NVS 里的凭据连局域网并**一直保持**
- `/api/ota` **常开**（不再是几十秒的一次性窗口）
- **BLE 继续跑**，靠 `CONFIG_ESP_COEX_SW_COEXIST_ENABLE=y` 软件共存，不切链路

配套约束：`wifi_sta_provision()` 存完凭据必须**立刻连网**；只存不连会造成
「App 配了网但设备永远不连」，必须重启才生效。

🔴 常连模式下 `/api/ota` 要求带请求头 `X-KF-Flash: keyferry-ota`，
挡住浏览器误触和扫描器乱 POST。工具已自动带。

🔴 `/api/ota` 不校验 Bearer token（契约规定 token 不可回读，会死锁），
改为「维护模式 `s_ota_mode` **或** 常连模式 `s_always_on` 才响应」。

#### ③ USB 烧录（手动 BOOT+RST）

**按住 BOOT → 点一下 RST/EN → 松开 BOOT**。得到 `VID_303A&PID_1001`，最稳。

#### ④ USB 烧录（远程进下载模式）

```bash
python firmware/tools/kf_flash_usb.py
```

BLE 发 `{"c":"bootloader"}` → 设备写 `RTC_CNTL_FORCE_DOWNLOAD_BOOT` 重启 → 进下载模式。

三个环境约束（都已在脚本里处理，但成功率不是 100%）：
1. **必须 `--after watchdog-reset`**。USB-JTAG 上 `hard-reset` 拉的是 DTR
   （实际连 GPIO0），复位后又回 `boot:0x0 (DOWNLOAD)`。
   `hard-reset` / `soft-reset` / 手工 RTS 脉冲全部失败。
2. 进入的下载模式枚举成 **`VID_303A&PID_0009`**，其 JTAG 接口（`MI_02`）在 Windows
   上缺驱动（Code 28）→ 串口**时好时坏**，常报 `PermissionError(13)`。
   脚本对端口做了多次重试。
3. **RTC 标志不会被 ROM 自动清**，写一次后每次复位都进下载模式（像变砖）。
   `app_main` 开头调 `kf_bootloader_clear_pending()` 自己清。

**稳定性说明**：自动路能走通，但 `PID_0009` 的 COM 在 Windows 上
经常报 `Unable to open port ... code 31`（时好时坏）。稳妥选其一：
- **手动 BOOT+RST** → 得到干净可用的 `VID_303A&PID_1001` 串口（最稳） →
  `idf.py -p COMx -b 460800 flash`；
- 或 `python tools/kf_flash_usb.py`（内部多次重试，见下）；
- 再不行退 `tools/kf_ota.py`（BLE OTA，~10 分钟）或 WiFi `tools/kf_flash_auto.py`。

#### ~~⑤ 设备热点 AP 烧录~~（已移除）

设备热点 AP 烧录已移除：固定公开密码 + 零鉴权，且会断掉 PC 的网络。
局域网 OTA 使用 `firmware/tools/kf_flash_auto.py`，约 12-17 秒（视网段而定）。

#### ⑥ BLE OTA（最慢）

```bash
python firmware/tools/kf_ota.py
```

吞吐约 2 KB/s。且固件若开启「连接后主动要求配对」，Windows 长传输会被打断。

### 烧录后必须退出下载模式

固件跑起来就**占用内部 USB PHY**（枚举成 HID+CDC 或 HID+MSC，取决于 `usb_mode`），
`USB-Serial-JTAG` 的 COM 口会**消失**。判别方法：

- `VID_303A&PID_1001` → 下载模式（JTAG/serial）
- `VID_303A&PID_4006` → 应用模式（HID+CDC 或 HID+MSC 复合，按 NVS `usb_msc` 选择）

### OTA 回滚：当前未启用

`esp_ota_set_boot_partition()` 把新分区标成 **PENDING_VERIFY**。理论上新固件启动后
**必须**调用 `esp_ota_mark_app_valid_cancel_rollback()`，否则 bootloader 会在下一次
复位时**自动回滚**到旧分区（现象：OTA 报「成功」、设备也重启，但新命令一律返回
`BLE_ATT_ERR_UNLIKELY`、`fw` 版本号不变，容易误判成「命令没实现」）。

🔴 但当前 sdkconfig **未开 `CONFIG_BOOTLOADER_APP_ROLLBACK_ENABLE`**，该机制不生效：
`ota.c` 的 `ota_mark_valid()` 目前是**死代码**，坏固件也不会自动回滚。所以现在不必
因为漏调它而担心回滚；**只有将来在 `sdkconfig.defaults` 打开该选项、真正启用回滚保护时**，
才必须在新固件 `app_main()` **最前面**调用 `ota_mark_valid()`（放在业务初始化之后，
初始化失败触发的重启会被误判成回滚，反而掩盖真正的问题）。

### 分区表

`partitions.csv`：`2×4MB OTA app` + `macro(1MB)` + `logs(256KB)`。
🔴 **改分区表需整片 USB 烧录**，OTA 更新不了分区表。

`macro` / `logs` 借 `spiffs` 标签，但固件用 `esp_partition_*` **裸读写**，不挂文件系统。

---

## 四、输入方式

设备**没有任何物理按键**。直接输入与脚本模式都由 App 发送后自动发 `{"c":"go"}` 触发。

| 方式 | 编码 / 模板 | 行为 | 中文 |
|---|---|---|---|
| GBK 简体 | `W400\|{payload_direct}` + Alt+GBK 十进制码 | 逐字敲进当前光标处 | ✅ |
| VUC | 同上，中文走微软拼音 `vuc` + 码点 | 逐字敲 | ✅ |
| UNICODE | 同上，中文走 Alt+Unicode 码点 | 仅 RichEdit 3.0+ 控件 | ✅ |
| 脚本串口 | `KF-COM.BAT`（CDC） | 整段文本写剪贴板 → `Ctrl+V` | ✅ |
| 脚本 U 盘 | `KF-UFD.BAT` + `KF-UFD.PS1`（MSC） | 同上，特殊键段 SendKeys 直发 | ✅ |

输入方式在 App 首页下拉选择，顺序为脚本串口（默认）/ 脚本U盘 / GBK 简体 / Unicode / VUC 拼音；脚本模式为实验性，需 PC 端脚本配合。

摆渡实际做的事：**不打开任何窗口**，用
`powershell -NoProfile -c "gc E:\KF.txt -Raw|scb"`
把 `KF.txt` 内容直接塞进剪贴板，然后 `Ctrl+V` 粘到用户当前光标处。

### 🔴 英文大小写：CapsLock 补偿

**现象**：用户开着 CapsLock 时，输入 `Hello` 得到 `hELLO` —— 大小写全反。

**根因**：HID 键盘发「Shift + 字母」得到大写还是小写，取决于主机 CapsLock：

| CapsLock | 发 Shift+字母 | 发裸字母 |
|---|---|---|
| 关 | 大写 ✅ | 小写 ✅ |
| 开 | **小写** | **大写** |

所以 CapsLock 开时，固定发 Shift 的做法会整体反转。

**解法**：主机通过 HID OUTPUT report 下发 LED 状态，`tud_hid_set_report_cb`
里解析并记录（`usb_device_set_led_state`）。键序引擎在 `keyseq_send_ascii()`
里读 `usb_device_caps_lock()`，开着就把待发字符的大小写**先翻转**，
经主机再反一次，最终输出与原文一致。

🔴 **LED 位定义按 USB HID 规范**：`bit0=NumLock, bit1=CapsLock, bit2=ScrollLock`。
网上不少教程写「bit0=Caps」，那是错的。

验证条件：设备自己发 CapsLock 切换，确保 Windows 广播 LED。

| CapsLock | 输入 | 实际输出 | 结果 |
|---|---|---|---|
| 关 | `Hello World 123` | `Hello World 123` | ✅ |
| 开 | `Hello World 123` | `Hello World 123` | ✅（补偿生效） |

### 🔴 空格被输入法吃掉

**现象**：输入 `Hello World 123`，得到 `HelloWorld123` —— 空格丢了。

**根因**：中文输入法下空格键被 IME 当「上屏/确认候选」。

**解法**：目标机保持英文输入法；当前模板不含 `Ctrl+Space`（设备发出的切换无效）。

**硬限制**：`Ctrl+Space` 是 **toggle 而不是「设为英文」**。

同一台机器连续发送时的状态迁移：

| 轮次 | Ctrl+Space 后状态 | 结果 |
|---|---|---|
| 1 | 中文 → 英文 | `Hello World 123` ✅ |
| 2 | 英文 → 中文 | `HelloWorld123` ❌ |
| 3 | 中文 → 英文 | `Hello World 123` ✅ |

**成功率约 50%，成败交替**。摆渡模式同样受影响（偶数次命令变全角，整条失败）。

**验证**：用 PC 端强制英文输入法后，直接输入 `KeyFerry-2026 Test!`、
`ABC XYZ` 全部正确 —— 说明**只要目标机处于英文输入法，一切正常**。

⇒ **问题不在固件，而在「固件无法确定性地把目标机切到英文」**：
- 所有输入法切换键（`Shift` / `Ctrl+Space` / `Win+Space`）都是 toggle
- 固件读不到 IME 状态，无法判断当前是中文还是英文
- Windows 没有「设为英文」的标准快捷键

**彻底解法（三选一）**：
1. **目标机加英文键盘布局**（设置 → 时间和语言 → 语言 → 添加「英语(美国)」）。
   最可靠，一次性设置，之后所有输入法相关毛病全消失。
2. **接受约 50% 成功率**，失败时再点一次发送（toggle 一次就翻回来）。
3. **PC 端跑一个小工具**，用 `ImmSetOpenStatus` 强制英文（需要装软件）。

当前模板不依赖 `Ctrl+Space`（已移除），建议采用方案 1（目标机加英文布局）。

### 中文如何变成按键

HID 键盘只能发扫描码，中文由 App 侧编码成键序指令流，固件逐字发送：

- **GBK 简体**：Alt + 小键盘十进制 GBK 码（按系统代码页 936 解释）。
- **VUC**：微软拼音 `vuc` + 十六进制码点 + 空格上屏。
- **UNICODE**：Alt + 十进制 Unicode 码点，仅 RichEdit 3.0+ 控件可靠。

脚本串口 / 脚本 U 盘模式不走上述编码，由 PC 端把整段文本写进剪贴板再 `Ctrl+V`。

### 中文输入法会干扰 ASCII 键序

**现象**：目标机处于中文输入法时，HID 敲出的字母可能被 IME 组合成其它字符，导致内容错误。
下面是一段历史示例（旧版摆渡命令，当前模板已不再发送这类命令）：

设备敲的是
```
powershell -NoProfile -c "gc E:\KF.txt -Raw|scb"
```
实际进运行框变成
```
powershell-NoProfile-吃"刚才E：、KF。TXT-Raw|scb
```
（`-c` → `吃`，`"gc` → `"刚才`，`E:` → `E：`，`KF.txt` → `KF。TXT`）

**根因**：目标机只装了中文输入法（`HKL=0x08040804`，无 en-US 键盘布局）。
HID 键盘发的是**扫描码**，必然先经过 IME。IME 在中文模式下把字母当拼音、
把标点转全角。这是 HID 自动化的固有障碍，不是固件 bug。

**「Shift 切换」不可依赖**：Shift 单击在**记事本里有效**、
在**运行框（Win+R）里无效**。

**解法：`Ctrl+Space` 切英文**

| 切换方式 | 记事本 | 运行框 |
|---|---|---|
| `Ctrl+Space` | ✅ | ✅ **采用** |
| `Shift` 单击（60ms） | ✅ | ❌ |
| `CapsLock` | ❌ 只是大写 | ❌ |

🔴 **`W1500` 不能省**：运行框刚弹出时 IME 还没就绪，600ms 时发
`Ctrl+Space` 会被丢掉。1500ms 稳定。

🔴 **修饰键单击必须按住 60ms**：`usb_device_send_key()` 平时按下 8ms，
但纯修饰键（`kc==0`）单击要让 IME 识别，必须 60ms。已按此实现。

⚠️ `Ctrl+Space` 是**切换**不是**设为英文**：若已处于英文模式，
按一下会切回中文。真遇到时再点一次发送，或手动切一次输入法。
这是「不改目标机系统设置」前提下最可靠的方案。

> 参考：业界成熟项目（ClawTouch、naturo、Rubber Ducky 系）的共识是
> **HID 打字必须目标机处于英文输入法**；它们要么要求用户切英文，
> 要么在 PC 端跑软件用 `KEYEVENTF_UNICODE` 绕过 IME。
> 本项目选择在固件里用 `Ctrl+Space` 自动切，不改目标机任何设置。

### 🔴 为什么用 `gc ... -Raw | scb` 而不是 `clip.exe`

| 方案 | 长度 | 中文 | BOM |
|---|---|---|---|
| `clip<E:\KF.txt` | 21 字符 | ✅ | ❌ **会带入 BOM**，首字符变 U+FEFF 乱码 |
| `powershell ... Set-Clipboard` | 67 字符 | ✅ | ✅ |
| **`powershell ... gc\|scb`** | **48 字符** | ✅ | ✅ **采用** |

- `clip.exe` 按控制台代码页解码 stdin，GBK 下中文乱码；且会把 UTF-8 BOM 一起塞进剪贴板。
- `Set-Clipboard`（别名 `scb`）走 PowerShell 的 Unicode 通道，不受代码页影响，自动去 BOM。
- **必须带 `-Raw`**：不带的话 `Get-Content` 返回行数组，管道进 `Set-Clipboard` 会丢换行。
- 命令越短越好：每个字符都要靠 HID 敲，48 字符比 104 字符快一倍多。

### 🔴🔴 HID 报告不能多带 Report ID

```c
// ❌ 错误写法
uint8_t report[9] = { 1, mod, 0, kc, 0,0,0,0,0 };   // 开头多一个 1
tud_hid_n_report(0, 1, report, 9);
```

`tud_hid_n_report()` 的第二个参数 `1` **已经**是 report_id，TinyUSB 会自己拼到前面。
数据里再放一个 `1`，主机会把 `report[0]=1` 当成 modifier 字节（`1` = LeftCtrl），
**整个 8 字节报告错位一格**。

**现象**：固件日志显示键序跑完、`nfail=0`（按键全部上报成功），
但记事本一个字都不进 —— 很容易误判成「USB 没通」或「主机没焦点」。

**正确写法**：数据只放 8 字节报告，不带 report_id 前缀。鼠标同理（5 → 4 字节）。

### 🔴 松键后必须留足 15ms

松键间隔 4ms 时，主机偶尔没处理完「松开」就来了下一次「按下」，
表现为**字符重复或夹杂引号**：`TEST99` → `TEST'9'9`。

时序：按下 → 8ms（纯修饰键 60ms）→ 松开 → **15ms**。

### 🔴 `key_delay` 建议 60ms 以上

默认 15ms 会丢键（`ABC123` → `ABC23`）。这是 USB 供电吃紧 + HID 轮询间隔共同导致的。

### 时序约束的验证数据

| 输入 | 记事本实际 | 原因 |
|---|---|---|
| `ABC123` | `ABC23` | key_delay=15ms 太短 |
| `HELLO123` | `HELL023` | key_delay=40ms 仍不够 |
| `TEST99` | `TEST'9'9` | 松键间隔 4ms 不够 → 改 15ms |
| `XYZ789` | `XYZ789` | ✅ 完全正确 |
| `中文搬运测试ABC` | `中文搬运测试ABC` | ✅ 摆渡全链路可用 |

---

## 五、BLE 配对

### 现行方案：Just Works（无配对码、不绑定）

**这是当前固件的实际配置**（`ble_svc.c:1056-1082`）：

| 项 | 值 | 理由 |
|---|---|---|
| `sm_io_cap` | `BLE_HS_IO_NO_INPUT_OUTPUT` | 设备无屏幕无键盘，只能是 Just Works |
| `sm_mitm` | `0` | Just Works 不提供 MITM，开了反而协商失败 |
| `sm_sc` | `0` | 关 LE Secure Connections，避免 NUMCMP 失败 |
| `sm_bonding` | `0` | 不产生 bond，避免每次重连弹框与陈旧密钥 |
| `sm_static_passkey` | **不调用** | 见下 |

🔴 **绝不调用 `ble_sm_configure_static_passkey()`**。那个 API 内部会
强制 `ble_hs_cfg.sm_mitm = 1`（见 NimBLE `ble_sm.c`），与 Just Works 冲突，
表现为「手机弹框要配对码但设备给不出」→ 30 秒超时 → 拆连接。

`protocol.h` 里的 `KF_BLE_PASSKEY` 是**不可达分支里的死配置**，不要引用它。

### 不采用「静态配对码」方案的约束

以下 io_cap 组合均不可用或带严重副作用：

| # | io_cap | 结果 |
|---|---|---|
| 1 | 不配 SMP | 设备不应答，直接失败 |
| 2 | `NO_INPUT_OUTPUT` | Just Works；部分 Android 回 `auth_req=0x2d`（带 MITM 位）→ 30 秒超时 → 拆连接 |
| 3 | `KEYBOARD_ONLY` + 静态码 | 双方都是"输入方"，没人显示码 → `status=1028`=`SMP_CONFIRM_VALUE_ERR`，全程不弹框 |
| 4 | `DISPLAY_ONLY` + 静态码 `123456` | 在一台 Android 13 设备上曾打通（弹框输码 → BOND_BONDED） |

组合 4 可打通，但代价是：
- 每台新设备首次连接都要手动输 6 位码
- 换手机要重新配对
- 某些 Android 版本（尤其 Android 12+ 强制 SC）会直接拒绝
- 密钥存 NVS 后出现「陈旧密钥导致连不上」，只能清 NVS 恢复

**结论：摆渡键盘是个人设备，蓝牙有效距离约 10 米，物理接触即授权。
Just Works 的便利性远大于配对码带来的边际安全性。**

（若将来确实需要认证，正确做法是给特征加 `BLE_GATT_CHR_F_WRITE_ENC`
让协议栈强制加密，而不是配静态码。当前所有特征都是无认证可写。）

### 🔴 绝不能主动 `ble_gap_security_initiate()`

见下节。这个调用会让 Android 进入配对流程，与 Just Works 冲突。

## 六、实现约束

以下约束属于「编译通过、枚举成功，但功能不正确」类型。

### MSC（U 盘）

1. **7 个 MSC 回调必须 weak** —— esp_tinyusb 的 `tud_msc_*_cb` 是强符号，按它自己的
   storage 句柄判断介质；本项目没注册 storage → 返回 `MEDIUM_NOT_PRESENT` →
   Windows 认定「无介质」，盘符出现但**容量 0 字节**。
   ⇒ `patch_esp_tinyusb.py` 的 `TARGETS` 把 7 个回调统一改 weak
   （`read10/write10/capacity/test_unit_ready/inquiry/start_stop/get_maxlun`），
   本项目在 `msc_ramdisk.c` 里强定义这 7 个。补丁按函数签名幂等，重复跑不叠加。
   `tud_msc_scsi_cb` **不在补丁列表**：0x1E 已被 TinyUSB `proc_builtin_scsi` 接管，
   沿用组件实现即可，避免丢掉组件的 sense key 上报。
   🔴 **组件管理器重拉后补丁会丢，每次构建前都要跑**（`build-and-flash.ps1` 已自动调用）。
2. **FAT12 几何**：`LBA0 引导 / LBA1–2 FAT / LBA3–4 根目录 / LBA5–111 数据`，
   按文件长度逐簇串 FAT 链（`KF.txt` 上限 34 簇 × 512B = 17,408B；固定区 2 个脚本
   `KF-UFD.BAT` 170B + `KF-UFD.PS1` 5,258B 合计 5,428B = 12 簇）。
    根目录按 1 个扇区、数据区从 LBA4 起会与根目录第二扇区重叠。
3. **根目录必须有卷标项**（attr `0x08`，名 `KEYFERRY   `）：只写 BPB 里的卷标，
   `vol` 会显示「无标签」。
4. **`KF.txt` 常驻根目录**（size=0 也在），因为 P2 档的 `if exist <盘>:\KF.txt`
   自定位依赖它存在。

### 键序引擎

1. **`Win+R` 后必须等待**：模板 `Win+R|{profile_cmd}|...` 没有等待，运行框还没弹出
    就开始打字，前几个字符被吞；正确形式为 `Win+R|W600|{profile_cmd}|...`。
2. **键序不能在 BLE 回调里同步跑**：一条命令约 86 字符 × (15ms + 12ms) ≈ 2.3 秒，
   在 `gatt_access_cb` 里同步执行会**卡住 NimBLE host 任务**（栈 4096）→
    手机侧表现为「发了 go 就没响应」。`keyseq_go()` 只做校验并 `xTaskCreate`。
3. **不补 `usb_device_send_key(0,0)`**：`usb_device_send_key` 内部已经发过松开报告，
   再补一次会让每字符多一个空报告，USB 供电吃紧时更容易触发主机重枚举。

### 内存与 NVS

1. **`cfg_apply` 的缓冲区必须 `static`**：栈上 4112 字节缓冲会超出 NimBLE host
    任务的 **4096** 字节栈 → 一写 CFG 设备就断连重启。
2. **`cfg_set_*` 必须 `nvs_commit`**：不提交时值只留在 NVS 缓存，掉电就丢。
   表现为「设置写成功、STATUS 也变了，但重新上电又回默认」。

### 编译期

1. esp_tinyusb **v2.x** 的 `tinyusb_config_t` 用 `TINYUSB_DEFAULT_CONFIG()` +
   `descriptor.full_speed_config`；v1 的 `device_descriptor` 等全部不存在。
2. 描述符宏准确名是 `TUD_HID_INOUT_DESCRIPTOR` / `TUD_MSC_DESCRIPTOR`（不是 INTF）。
3. **`CONFIG_TINYUSB_HID_COUNT` 必须 ≥1**，否则 `tud_hid_n_report` 无定义导致链接失败。
4. mDNS 已整体移除：主动广播设备名与固件版本是净负面；STATUS 已上报 IP。
5. C 语言没有数字分隔符（`0x4B46_5946u` 报 `invalid suffix`），
   数组初始化必须带花括号。

---

## 七、模块地图

| 文件 | 职责 |
|---|---|
| `app_main.c` | 启动编排（含 LED 报告解析）+ `kf_switch_link()` 链路单选互斥 |
| `protocol.h` / `event_codes.h` | 契约常量（平台无关，host 单测共用） |
| `usb_device.c` | HID 复合描述符、键盘/鼠标 report、端点就绪轮询、LED 状态 |
| `msc_ramdisk.c` | **56KB** 片内 SRAM FAT12 镜像、根目录仅 3 个文件（`KF.TXT` + `KF-UFD.BAT` + `KF-UFD.PS1`）、**SCSI WRITE 一律拒绝** |
| `transport.c` | 契约 §1 **六步校验** → 写盘 → `READY(seq)`；`consume_ready(seq)` 比较后清除 |
| `keyseq.c` | 键序模板展开、模式 A/B 分派、GO/CANCEL（`s_busy` 用 C11 原子 CAS） |
| `ble_svc.c` | NimBLE GATT 8 特征、STATUS/CMD 分派、配对、广播看门狗、JSON 深度预检 |
| `wifi_sta.c` | STA + 4 个业务 HTTP 端点 + `/api/ota`（维护窗口与开机常连均注册）+ Bearer token + **开机常连** + 断线重连 |
| `cfg.c` / `logbuf.c` / `macro.c` | NVS 设置 / 日志 PSRAM 环 / 常用文本 |
| `led.c` / `script_link.c` / `boot_loader.c` | 已纳入构建：WS2812 状态灯 / CDC 脚本链路 / 免按键进下载模式（`RTC_CNTL_FORCE_DOWNLOAD_BOOT`） |
| ~~`keymatrix.c` / `knob.c`~~ | 未纳入构建：只有配置存根、无 GPIO 读取、零调用。12 键/EC11 需重建 |
| `ota.c` | 双分区 OTA：互斥锁 + `esp_ota_abort` + `SEQUENTIAL_WRITES` |

**未纳入构建的模块**：

- `ota_ap.c/.h`（设备热点烧录）—— 固定公开密码 + 零鉴权；且直接 `esp_wifi_init`
  不复用，与开机常连冲突，无法共存。局域网方案已完全覆盖。
- mDNS —— 主动广播设备名 + 固件版本是净负面；STATUS 已上报 IP。

**MSC 不使用 esp_tinyusb 的 storage 封装**：
官方三条路径在本项目约束下全部不可用 ——
① `tinyusb_msc_new_storage_spiflash()` 走 `wear_levelling` + flash 分区，
违背「片内 SRAM / 掉电即失 / 不留明文 / 不磨损 flash」四条约束；
② `_sdmmc()` 需要 SD 卡，硬件上没有；
③ `_blockdev()` 通用块设备被 `TINYUSB_MSC_BDL_SUPPORTED` 门控在
`ESP_IDF_VERSION >= 6.0.4`（本项目 5.5.6），且其内部明确拒绝 `read_only`
块设备（`storage_blockdev.c:192`）。
所以必须用 TinyUSB 原生 `tud_msc_read10_cb` / `tud_msc_write10_cb` 自己实现块读写。
注意 `tusb_msc_storage_init_spiflash()` 是 v1 旧名，2.4.0 已改名。

---

## 八、红线

- **日志永不记录正文**：字段只有 `ts/lv/code/link/seq/len/ms/a1/a2`，无正文开关
- `wifi_pass` / `token` 不进日志、不回读、不打印
- **BLE 单次 ATT 写上限 = MTU−3 = 514 字节**，即一帧最多 **507 字节正文**；
  超过 507 字节必须分片（`transport.c` 的 `s_chunk_*` + App `Frame.buildChunk`）。
  BLE 单帧 507 字节以上必须分片；HTTP 单次正文上限同 `KF_CONTENT_MAX_LEN_DEFAULT`（8192 字节）
- `KF.txt` 强制 **UTF-8 带 BOM + CRLF**
- 链路**单选互斥**：BLE 与热点不同时跑
- HTTP 共 5 个端点：业务 4 个 `/api/text`、`/api/status`、`/api/log`、`/api/config`，
  外加 `/api/ota`（维护窗口 `KF_WIFI_LAN_OTA` 与开机常连 `KF_WIFI_LAN_ALWAYS` 均注册，
  热点模式不注册）；无 `/api/wifi`、无源码传输
- **GPIO33–37 被 Octal PSRAM 占用，全部禁用**

---

## 九、host 单测（不需要 ESP-IDF）

```bash
cd test/host && cmake -B build && cmake --build build && ctest --test-dir build
```

`keyseq.c` / `logbuf.c` / `transport.c` 用 `KEYFERRY_HOST_TEST` 宏隔离 IDF include
与 I/O，host 测的是**同一份算法**，不是另抄一份镜像。

测试点：模板展开与 `W<n>`、六步校验全分支、日志环形覆盖与 JSONL 字段白名单。
