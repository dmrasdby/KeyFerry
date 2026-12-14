# firmware/tools —— 固件调试与烧录脚本

全部用 **Windows 主机 Python** 跑：

```
python firmware\tools\<脚本>.py
```

依赖：`bleak`（BLE）、`pyserial` + `esptool`（USB 烧录），用 `pip install` 安装。

> 🔴 若 `python` 不在 PATH，改用 Python 解释器的完整路径。
> 🔴 脚本里的中文输出在 GBK 控制台可能报 `UnicodeEncodeError`，所以**不要用 emoji**
> （`⚠ ✅ ⇒` 这些会炸），用 `[警告]` / `=>` 代替。

---

## 一、烧录（按推荐度）

| 脚本 | 用途 | 需按键 | 说明 |
|---|---|---|---|
| **`kf_flash_auto.py`** ⭐ | **局域网自动发现烧录** | **否** | **日常首选** |
| `kf_ota_lan.py` | 局域网烧录（BLE 下发凭据） | 否 | 首次配网用 |
| `kf_flash_usb.py` | USB 烧录（远程进下载模式） | 否 | 成功率不是 100% |
| `kf_ota_wifi.py` | 设备热点 AP 烧录 | 否 | **会断 PC 网络**，不推荐 |
| `kf_ota.py` | BLE OTA | 否 | 约 2 KB/s，最后手段 |

### `kf_flash_auto.py`（推荐）

```bash
python firmware/tools/kf_flash_auto.py                 # 自动扫描 + 烧录
python firmware/tools/kf_flash_auto.py --ip <device-ip>
python firmware/tools/kf_flash_auto.py -f build/keyferry.bin --no-wait
```

自动扫本机所在网段（含多网卡）→ 找设备 → `POST /api/ota` → 等重启上线。
典型耗时 12-13 秒，**不用碰设备、不用按键、不用连 BLE**。

识别特征：`GET /api/status` 返回 **401**（要 token）+ `GET /api/ota` 返回 **405**（只收 POST）。
两个同时成立才算命中。🔴 只认 200 会漏掉设备。

前提：设备已配过网（NVS 有凭据）且固件含「开机常连」功能。

### `kf_ota_lan.py`

先用 BLE 把 Wi-Fi 凭据下发给设备，再 POST。设备没配过网时用这个。

### `kf_flash_usb.py`

BLE 发 `{"c":"bootloader"}` → 设备写 RTC 标志重启进下载模式 → esptool 烧录。
🔴 必须 `--after watchdog-reset`（`hard-reset` 拉的是 DTR，实连 GPIO0，复位后又回下载模式）。

---

## 二、验证与诊断

| 脚本 | 用途 |
|---|---|
| `kf_verify_protocol.py` | **协议一致性自检**（逐项断言，数量随协议演进）。改完固件先跑这个 |
| `kf_read_pairlog.py` | 读 LOG 特征，重点看配对事件（`2009`）与 SMP 配置位 |
| `kf_ble_test.py` | BLE 基础连通性测试 |
| `kf_app_send.py` | 模拟 App 通过 adb `ACTION_SEND` 发内容 |
| `kf_boot_app.py` | 让设备从下载模式重启回应用模式 |

### `kf_verify_protocol.py`

```bash
python firmware/tools/kf_verify_protocol.py
```

覆盖：GATT 8 特征枚举、STATUS 字段、CFG 读写与敏感键拒绝、
帧校验全分支、日志 schema 白名单。**全部通过才算正常。**

### `kf_read_pairlog.py`

读 LOG 特征并解码。重点看 `2009`（`KF_EVT_BLE_PAIR_DISP`）：
- 初始化时：`seq` = 静态码值、`a1` = API 返回值、`a2` = SMP 配置位图
  （bit0=static_passkey, bit1=sm_sc, bit2=sm_mitm, bit3=sm_bonding）
- 配对中：`a1` = `BLE_SM_IOACT_*` 的 action 值

Just Works 正常时 `a2 = 0`（四项全 0）。

---

## 三、搬运功能测试

| 脚本 | 用途 |
|---|---|
| `kf_test_carry.py` | 摆渡/直接输入全流程测试（自动清理残留运行框） |
| `kf_caps_test.py` | **CapsLock 大小写补偿专项测试** |

### `kf_caps_test.py`

```bash
python firmware/tools/kf_caps_test.py off    # CapsLock 关闭
python firmware/tools/kf_caps_test.py on     # CapsLock 开启
```

发 `Hello World 123`，对比记事本实际输出。两种 CapsLock 状态都应输出正确。

### 测试脚本的环境约束（都已在代码里处理）

1. **残留的「运行」对话框会抢焦点**：命令执行失败时运行框不关闭，
   后续所有按键（包括 `Ctrl+V`）都进了运行框。脚本开头会清理。
2. **Windows 前台锁定**：非前台进程调 `SetForegroundWindow` 会被拒。
   解法：把记事本移到屏幕空白区（避开「设置」等窗口）再**点击**它。
3. **记事本用 `RichEditD2DPT`** 不是 `Edit`，`WM_GETTEXT` 要发对控件。
4. **`Ctrl+Space` 是 toggle**：连续测试会交替中英文，导致约 50% 成功率。
   这不是固件 bug，详见 `firmware/README.md` 同名章节。

---

## 四、事件码速查（`main/event_codes.h`）

| 码 | 含义 | 备注 |
|---|---|---|
| `1000` | USB 枚举 | 诊断时 `a1` 被借用来记 LED 值 |
| `2000/2001` | BLE 连接/断开 | |
| `2006/2007` | 加密成功/失败 | `2007` 的 `a1` 是 SMP 错误码 |
| `2009` | 配对/静态码诊断 | 见上 |
| `3000/3003/3004` | 收帧/写盘成功/进 READY | |
| `4000/4001/4002/4003` | 键序开始/单步失败/完成/用户取消 | |
| `3010` | 模板展开结果 | `a1`=步数 `a2`=rc（按键失败次数已拆到 `3012`） |
| `2100/2102` | WiFi 凭据下发成功 / STA 拿到 IP | |
| `7006` | 局域网常连启动 | |

`nfail`（`3012` 的 `a1`）> 0 说明有按键上报失败，优先查 USB 供电
（开发板缺 220µF VBUS 储能电容）。
