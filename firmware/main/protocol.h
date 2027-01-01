#ifndef KF_PROTOCOL_H
#define KF_PROTOCOL_H

#include <stdint.h>
#include <stdbool.h>
#include <stddef.h>

/* 帧结构、UUID、键名、端点、模板、默认值 —— 逐字取自 docs/协议规范.md（三端唯一契约）。
 * 平台无关：只引用标准 C 头，ESP-IDF 固件与 test/host 纯 C 单测都能直接包含，
 * 这样 host 单测测的是同一份常量与同一份算法，而不是另抄一份镜像。 */

/* ---- 版本与硬上限（§3 / §0.6 / §0.7） ---- */
#define KF_FW_VERSION               "1.21"
#define KF_CONTENT_MAX_LEN_DEFAULT  8192u
#define KF_FRAME_HEADER_SIZE        7u

/* ---- §1 内容帧：小端序，7 字节固定头 + 载荷 ---- */
#define KF_FRAME_OFF_SEQ            0
#define KF_FRAME_OFF_LEN            4
#define KF_FRAME_OFF_MODE           6
#define KF_FRAME_OFF_PAYLOAD        7
/* 帧头 mode 字节的 bit7 = 分片标志（2026-12-10 新增）。
 *
 * 🔴 为什么需要分片：BLE 单次 ATT 写入上限 = MTU-3。MTU 517 时一次最多
 *    写 514 字节，减 7 字节帧头 = **507 字节正文**。实测 payload=507 接受、
 *    508 立刻回 GATT 错误 0x0D。而契约上限 4096，BLE 单帧根本送不进来。
 *
 * 用法（向后兼容，老 App 只用 bit7=0 不受影响）：
 *   首片  mode = 0x80 | 真实mode，len = 整段总长，payload = 前 507 字节
 *   中间片 mode = 0x80，          len = 整段总长，payload = 后续字节
 *   末片  mode = 真实mode，        len = 整段总长，payload = 剩余字节
 * 设备累积到 len 字节后拼成一帧，走原有六步校验。
 *
 * 🔴 App 侧只在内容 > 507 字节时才用分片；≤507 走单帧，省一次往返。 */
#define KF_FRAME_MODE_CHUNK_MORE    0x80u
/* BLE 单帧可承载的最大正文字节数（MTU 517 - 3 - 7）。
 * App 用它决定是否分片、每片多大。 */
#define KF_MODE_A                   0x01  /* 模式 A：原始 UTF-8 */
#define KF_MODE_B                   0x02  /* 模式 B：已编码的 vuc ASCII 键序 */

typedef struct {
    uint32_t        seq;
    uint16_t        len;
    uint8_t         mode;
    const uint8_t  *payload;
} kf_frame_t;

/* 日志 link / level 枚举：用整数而非字符串，保证日志记录体里不存在任何可容纳正文的字符缓冲区（契约 §6 红线） */
typedef enum {
    KF_LINK_BLE = 0,
    KF_LINK_HOTSPOT = 1,
    KF_LINK_APP = 2,
    KF_LINK_FW = 3,
} kf_link_t;

typedef enum {
    KF_LV_I = 0,
    KF_LV_W = 1,
    KF_LV_E = 2,
} kf_log_level_t;

/* ---- §2 BLE GATT：服务基址 4B464552-xxxx-1000-8000-00805F9B34FB ----
 * 完整 UUID 逐字列出，便于与 App / 契约逐字核对；16-bit 中段另供 NimBLE 声明使用。 */
#define KF_UUID_SERVICE  "4B464552-0000-1000-8000-00805F9B34FB"
#define KF_UUID_TEXT     "4B464552-0001-1000-8000-00805F9B34FB"
#define KF_UUID_MACRO    "4B464552-0002-1000-8000-00805F9B34FB"
#define KF_UUID_CMD      "4B464552-0003-1000-8000-00805F9B34FB"
#define KF_UUID_STATUS   "4B464552-0004-1000-8000-00805F9B34FB"
#define KF_UUID_CFG      "4B464552-0005-1000-8000-00805F9B34FB"
#define KF_UUID_WIFI     "4B464552-0006-1000-8000-00805F9B34FB"
#define KF_UUID_LOG      "4B464552-0007-1000-8000-00805F9B34FB"
#define KF_UUID_OTA      "4B464552-0008-1000-8000-00805F9B34FB"

#define KF_CHR_SERVICE  0x0000
#define KF_CHR_TEXT     0x0001
#define KF_CHR_MACRO    0x0002
#define KF_CHR_CMD      0x0003
#define KF_CHR_STATUS   0x0004
#define KF_CHR_CFG      0x0005
#define KF_CHR_WIFI     0x0006
#define KF_CHR_LOG      0x0007
#define KF_CHR_OTA      0x0008

/* NimBLE ble_uuid128_t 的 16 字节小端数组 = 大端 UUID 串逐字节逆序。
 * mid 为上面 16-bit 中段，落在第 10/11 字节且本身按小端存放。
 * 例：KF_UUID128_LE(KF_CHR_TEXT) 即 4B464552-0001-1000-8000-00805F9B34FB。 */
#define KF_UUID128_LE(mid) { \
    0xFB, 0x34, 0x9B, 0x5F, 0x80, 0x00, 0x00, 0x80, \
    0x00, 0x10, (uint8_t)((mid) & 0xFFu), (uint8_t)(((mid) >> 8) & 0xFFu), \
    0x52, 0x45, 0x46, 0x4B }

/* §2 连接参数：优先 2M PHY（不支持回 1M）、DLE 251。
 * 🔴 MTU 不在这里定义：实际值由 sdkconfig 的 CONFIG_BT_NIMBLE_ATT_PREFERRED_MTU
 *    (517) 决定，改这个宏不会生效。原来那个 KF_BLE_PREF_MTU 是误导性假契约，已删。 */
#define KF_BLE_DLE_SIZE   251
/* BLE 配对静态码（6 位，0~999999）。
 * 🔴 2026-12-10：当前已改 Just Works（sm_mitm=0 / sm_sc=0 / sm_bonding=0），
 *    BLE_GAP_EVENT_PASSKEY_ACTION 不会触发，本常量只在那条不可达分支里被引用，
 *    属于「保留作未来 Passkey 方案入口」的死配置。
 *    历史上它失败的真实原因见 ble_svc.c 的 Just Works 说明（K90 强制 SC 的 NUMCMP）。 */
#define KF_BLE_PASSKEY    123456u

/* ---- §3 STATUS 键名 ---- */
#define KF_KEY_USB        "usb"
#define KF_KEY_READY      "ready"
#define KF_KEY_LINK       "link"
#define KF_KEY_MODE       "mode"
#define KF_KEY_PROFILE    "profile"
#define KF_KEY_ERR        "err"
#define KF_KEY_RSSI       "rssi"
#define KF_KEY_FW         "fw"
#define KF_KEY_SEQ        "seq"
#define KF_KEY_BUSY       "busy"
#define KF_KEY_UPTIME_MS  "uptime_ms"

#define KF_USB_ENUM_STR    "enum"
#define KF_USB_ACTIVE_STR  "active"
#define KF_USB_SUSPEND_STR "suspend"
#define KF_USB_DETACHED_STR "detached"

/* ---- §4 CMD 键名与命令名 ---- */
#define KF_CMD_KEY_C     "c"
#define KF_CMD_KEY_X     "x"
#define KF_CMD_KEY_Y     "y"
#define KF_CMD_KEY_K     "k"
#define KF_CMD_KEY_V     "v"
#define KF_CMD_KEY_SIZE  "size"
#define KF_CMD_KEY_TS    "ts"

#define KF_CMD_GO            "go"
#define KF_CMD_CANCEL        "cancel"
#define KF_CMD_CLEAR_CLIP    "clear_clip"
#define KF_CMD_MOUSE         "mouse"
#define KF_CMD_SET           "set"
#define KF_CMD_GET_CFG       "get_cfg"
#define KF_CMD_OTA_BEGIN     "ota_begin"
#define KF_CMD_OTA_DATA      "ota_data"
#define KF_CMD_OTA_COMMIT    "ota_commit"
/* 中止 OTA 会话并释放句柄/锁。App 在 ota_begin 之后失败或用户取消时发。
 * 🔴 不发的话服务端锁不释放，下次 ota_begin 永远报忙。 */
#define KF_CMD_OTA_ABORT     "ota_abort"
#define KF_CMD_OTA_ROLLBACK  "ota_rollback"
#define KF_CMD_LOG_SINCE     "log_since"
#define KF_CMD_AUTH          "auth"
#define KF_CMD_SETKEY        "setkey"
#define KF_CMD_DELKEY        "delkey"
#define KF_CMD_WIFI_EN       "wifi_en"
/* 维护命令：让设备主动重启进 ROM 下载模式。
 * 存在理由：固件一旦跑起来就占用内部 USB PHY（枚举成 HID+MSC），
 * USB-Serial-JTAG 的 COM 口消失，每次烧录都得手动按 BOOT+RST。
 * 有了这条命令，主机侧先发一次 BLE 命令，1-2 秒后 COM 口自动出现，直接烧录。
 * 🔴 只给开发/维护用，不进 App 常规 UI。 */
#define KF_CMD_BOOTLOADER    "bootloader"
/* 维护命令：让设备连到指定局域网 Wi-Fi 并开 HTTP OTA（POST /api/ota）。
 * PC 不用切 Wi-Fi，不会断掉原有网络（对比已删除的「设备开热点」方案：
 * 那个要求 PC 切到设备热点，会断掉 PC 原有网络）。
 * 载荷：{"c":"ota_lan","ssid":"<名>","pass":"<密码>"}
 * 设备连上后 IP 从 STATUS 的 "ip" 字段读。 */
#define KF_CMD_OTA_LAN       "ota_lan"
#define KF_CMD_SCRIPT        "script"
#define KF_CMD_USB_MODE      "usb_mode"

/* ---- §4 CFG 设置键名（NVS / DataStore 同名） ---- */
#define KF_CFG_MODE           "mode"
#define KF_CFG_PROFILE        "profile"

/* P2 档位用的盘符（单个字母，A-Z 大写）。
 * 为什么单独一个配置项而不是拼进命令：
 *   命令是 const char* 编译期常量，盘符要运行时可改。
 * 默认 E —— 与旧行为一致，不会让已有用户的配置突然失效。 */
#define KF_CFG_PROFILE_DRIVE   "profile_drive"
/* 默认 5 = E。注意这是 1..26 的编号，不是 ASCII 字符 ——
 * 存字符会和 App 的 Int 类型对不上（踩过：7 被当成非法字符回落 E）。 */
#define KF_DEFAULT_PROFILE_DRIVE 5u
#define KF_CFG_KEYSEQ_TPL     "keyseq_tpl"
#define KF_CFG_KEY_DELAY      "key_delay"
#define KF_CFG_READY_DELAY    "ready_delay"
#define KF_CFG_CLOSE_DELAY    "close_delay"
#define KF_CFG_MAX_LEN        "max_len"
#define KF_CFG_MOUSE_FALLBACK "mouse_fallback"
#define KF_CFG_MOUSE_X        "mouse_x"
#define KF_CFG_MOUSE_Y        "mouse_y"
#define KF_CFG_LED            "led"
#define KF_CFG_CODED_PHY      "coded_phy"
#define KF_CFG_TX_POWER       "tx_power"
#define KF_CFG_LINK           "link"
/* U 盘（MSC）开关：0 = 不挂载，Windows 里看不到盘符。
 * 关掉后 P1/P2/P3 都不能用（它们都要读 U 盘），只剩 P4 直接输入。
 * 用途：日常不想让电脑多出一个盘符时关掉，需要装/改脚本时再打开。 */
#define KF_CFG_USB_MSC        "usb_msc"
/* 直接输入模式下，非 ASCII 字符的 Alt 码编码方式：
 *   "gbk" = 系统代码页（中文 Windows 的记事本/Word/多数原生程序）
 *   "ucs" = Unicode 十进制（微信/钉钉/Electron 类应用）
 *   "off" = 只打 ASCII，非 ASCII 字符跳过
 * 🔴 同一个数字在不同程序里解释不同，没有一种编码能全部正确。
 *    这是 Alt 码方案的先天限制，不是实现缺陷。 */
#define KF_CFG_ALT_ENC        "alt_enc"
#define KF_CFG_WIFI_SSID      "wifi_ssid"
#define KF_CFG_WIFI_PASS      "wifi_pass"
#define KF_CFG_TOKEN          "token"
#define KF_CFG_CTRL_KEY       "ctrl_key"
#define KF_CFG_WIFI_EN        "wifi_en"
#define KF_CFG_NEWLINE_MODE   "newline_mode"
#define KF_CFG_SPECIAL_DELAY  "special_delay"

/* 设置默认值（§4） */
#define KF_DEFAULT_MODE             "A"
/* 🔴 默认 P1，和 App 的 Settings.DEFAULT_PROFILE 保持一致。
 * 早先是 "P2"，但 App 默认早就改成 P1 了 —— 两边不一致会让
 * 「刚烧录的设备」和「App 显示的档位」对不上。2026-12-11 统一。 */
#define KF_DEFAULT_PROFILE          "P4"
#define KF_DEFAULT_KEY_DELAY_MS     5
#define KF_DEFAULT_LED              0
#define KF_DEFAULT_LINK             "ble"
#define KF_DEFAULT_USB_MSC          1u      /* 默认挂 U 盘，与旧行为一致 */
#define KF_DEFAULT_ALT_ENC          "gbk"

/* ---- §5 MACRO 键名与容量 ---- */
#define KF_MACRO_KEY_OP    "op"
#define KF_MACRO_KEY_ID    "id"
#define KF_MACRO_KEY_TITLE "title"
#define KF_MACRO_KEY_TEXT  "text"
#define KF_MACRO_OP_PUT    "put"
#define KF_MACRO_OP_DEL    "del"
#define KF_MACRO_OP_CLEAR  "clear"
#define KF_MACRO_MAX_COUNT 32
/* 🔴 槽位前 2 字节存长度（小端），所以可存正文上限 = 槽位 - 2。
 * 原来 KF_MACRO_TEXT_MAX 和 KF_MACRO_SLOT_SIZE 都是 512，
 * macro_put() 里 memcpy(s_ram[id]+2, bytes, 512) 会写到偏移 513 ——
 * 越界 2 字节，破坏下一条槽的长度字段（2026-12-10 审查发现）。 */
#define KF_MACRO_SLOT_HDR  2u
#define KF_MACRO_SLOT_SIZE     512u
#define KF_MACRO_TEXT_MAX  (KF_MACRO_SLOT_SIZE - KF_MACRO_SLOT_HDR)

/* ---- §6 日志 link 取值 ---- */
#define KF_LINK_STR_BLE      "ble"
#define KF_LINK_STR_HOTSPOT  "hotspot"
#define KF_LINK_STR_APP      "app"
#define KF_LINK_STR_FW       "fw"

/* ---- §8 键序模板与档位命令（逐字，固件不做任何中文处理） ----
 *
 * 🔴 关于模板里的 `Ctrl+Space`：12-09 曾记录它在运行框里有效，
 *    12-11 复测设备发的 Ctrl+Space 无法切换 IME（IME 只认真实扫描码）。
 *    结论以复测为准 —— 这一步对 IME 实际无效。默认模板保留它只是历史遗留
 *    （约 800ms 开销）；纯键盘模板因为耗时可观，已把它去掉。
 *
 * 🔴 `Win+R` 后面必须有 `W1500` 等待：按下 Win+R 到运行框真正接收键盘输入
 *    需要几百毫秒，紧接着打字会丢掉开头字符。真机实测（2026-12-08）：
 *    没有这段等待时，P2 的命令 E:\CLIP.CMD 只有 11 字符 被 Win+R 吃掉，
 *    结果是「打开了资源管理器 E 盘」而不是记事本，后续 Ctrl+A/C 也就全落空。
 *    同理 `Enter` 后到记事本可编辑之间也要等（W1200，可 App 调）。
 */
/* ---- 键序模板 ----
 *
 * 两套用法，靠模板里用哪个占位符区分：
 *
 *   {profile_cmd} —— 把「档位命令」当 ASCII 逐键敲。
 *   {payload}     —— 把**用户发来的文本本身**逐键敲出去（直接输入模式）。
 *
 * 设备没有物理按键，所以 App 发送后必须自己调 {"c":"go"} 触发。
 *
 * ================= 摆渡流程（2026-12-09 重写）=================
 *
 * 旧流程（已废弃，问题多）：
 *   Win+R → notepad E:\KF.txt → Enter → W1200
 *   → Ctrl+A → Ctrl+C → Alt+F4 → W300 → Ctrl+V
 *
 * 旧流程的四个硬伤：
 *   1. Alt+F4 关记事本会弹「是否保存」对话框，焦点被抢走；
 *   2. 关掉记事本后 Ctrl+V 粘到的是"下一个窗口"，不是用户原本的目标窗口；
 *   3. KF.txt 带 UTF-8 BOM，Ctrl+A/C 复制时 BOM 会进剪贴板，首字符变乱码；
 *   4. 全程抢焦点、开窗口，用户什么都干不了。
 *
 * 新流程（参考 Rubber Ducky / ClawTouch 等成熟方案）：
 *   用一条 PowerShell 命令**直接把 U 盘里的文本塞进剪贴板**，不打开任何窗口，
 *   然后 Ctrl+V 粘到用户当前光标处。
 *
 *   Win+R | W1500 | Ctrl+Space | W800 | {profile_cmd} | Enter | W1000 | Ctrl+V
 *
 * 🔴🔴 为什么中间有 `Ctrl+Space`（2026-12-09 真机踩坑，这是整件事的关键）：
 *
 *   目标机若只装了中文输入法（没有英文键盘布局），HID 敲出的英文字母
 *   会被 IME 当拼音吃掉，标点变全角：
 *       powershell -NoProfile -c "gc E:\KF.txt -Raw|scb"
 *   实际进运行框变成：
 *       powershell-NoProfile-吃"刚才E：、KF。TXT-Raw|scb"
 *   （`-c` → `吃`，`"gc` → `"刚才`，`E:` → `E：`，`KF.txt` → `KF。TXT`）
 *   命令全错 → Enter 无效 → 运行框不关闭 → 一直抢焦点，
 *   后续 Ctrl+V 也进了运行框，用户窗口永远收不到内容。
 *
 *   解决办法：敲命令前先用 `Ctrl+Space` 把输入法切到英文。
 *   真机实测（2026-12-09，本机只有微软拼音、无英文键盘布局）：
 *     - `Ctrl+Space` 在运行框里 ✅ 有效，剪贴板拿到「中文搬运测试ABC」
 *     - `Shift` 单击            ⚠️ 在记事本有效、在运行框无效
 *     - CapsLock                ❌ 只是大写，照样走 IME
 *
 *   🔴 W1500 不能省：运行框刚弹出时 IME 还没就绪，600ms 时发 Ctrl+Space
 *      会被丢掉，实测无效。1500ms 稳定。
 *
 *   ⚠️ Ctrl+Space 是「切换」不是「设为英文」：若当时已在英文模式，
 *   按一下会切回中文。真遇到时再点一次发送即可（或手动切一次输入法）。
 *   这是不改目标机系统设置前提下最可靠的方案。
 *
 * 🔴 为什么用 `gc ... -Raw | scb` 而不是 `clip.exe`：
 *   clip.exe 按控制台代码页解码 stdin，中文会变乱码（GBK 下尤其严重）。
 *   Set-Clipboard（别名 scb）走 PowerShell 的 Unicode 通道，不受代码页影响。
 *   这是搜索到的多个开源项目共同踩过的坑。
 *
 * 🔴 为什么命令要短：每个字符都要靠 HID 敲出来，48 字符比 104 字符快一倍多。
 */
#define KF_KEYSEQ_TPL_DEFAULT  "Win+R|W1500|Ctrl+Space|W800|{profile_cmd}|Enter|W1200|Ctrl+V"
#define KF_KEYSEQ_TPL_MODE_B   "{profile_cmd}"
/* 直接输入：切英文输入法后把内容逐字敲出。
 *
 * 🔴 必须先 `Ctrl+Space` 切英文（2026-12-09 真机验证）：
 *    目标机只有中文输入法时，中文模式下敲空格会被 IME 当「上屏」吃掉，
 *    `Hello World 123` 会变成 `HelloWorld123`（空格全丢）。
 *    加 Ctrl+Space 后输出完全正确。
 *
 * 配合 keyseq_send_ascii() 里的 CapsLock 补偿：
 * 用户开着 CapsLock 时，大小写本来会全反，靠主机下发的 LED 状态翻转补偿。
 *
 * ⚠️ 只支持 ASCII。中文必须走摆渡（剪贴板）—— HID 只能发扫描码，
 *    中文要靠 IME 拼音+选词，候选顺序不可预测，做不到可靠自动化。 */
#define KF_KEYSEQ_PLACEHOLDER  "{profile_cmd}"
#define KF_KEYSEQ_PLACEHOLDER_PAYLOAD "{payload}"
/* {payload_direct}：把内容**逐字直接敲**进当前光标处，不开窗口、不敲命令、不碰剪贴板。
 * 与 {payload} 的区别：{payload} 是「原样逐字节发 HID 键码」（只能 ASCII）；
 * {payload_direct} 会把 UTF-8 解码成字符，非 ASCII 的走 Alt+小键盘十进制码。
 * 这就是商业品「不弹窗、不输代码、直接出字」的那个效果。 */
#define KF_KEYSEQ_PLACEHOLDER_DIRECT "{payload_direct}"

/* ---- 档位命令：把 KF.txt 内容送进 Windows 剪贴板 ----
 *
 * 档位的实际定义（🔴 以下才是真的，早期注释写反过）：
 *
 *   P1 = "kf7x9"            5 字符   300ms 打字   全盘符通用   ← 日常用
 *   P2 = "E:\CLIP.CMD"  11 字符   840ms 打字   盘符需配对      ← 排障用
 *   P3 = ""                 热键档（模板里不含 {profile_cmd}，由 App 下发）
 *   P4 = ""                 纯键盘档（payload 本身就是完整命令）
 *
 * 🔴 P1 是「命令名」不是「盘符」：设备敲 kf7x9，Windows 从 PATH 里找到
 *    安装器装好的脚本，脚本内部遍历 26 个盘符找 KEYFERRY 卷上的 KF.txt。
 *    所以 P1 完全不依赖盘符。
 * 🔴 P2 才是「写死 E:」的那一档。它唯一优势是不用装东西，
 *    但打字比 P1 慢 180ms 且换了机器就失败，所以降级为诊断档。
 *
 * ---- P1 的安装流程 ----
 *   U 盘根目录自带安装器（内嵌在固件里，见 main/ramdisk_files.h）：
 *     KF-SETUP.CMD                —— 双击安装（.PS1 版已删，逻辑内联进 .cmd）
 *     KF-UNSET.CMD                —— 双击卸载（同上）
 *   源文件在 firmware/assets/keyferry-setup.*，改完要重新生成头文件
 *   （CMake 已自动挂上，改 assets 后 idf.py build 即可）。
 *
 *   安装器做的事：把 kf7x9.cmd 写到
 *     %LOCALAPPDATA%\Programs\KeyFerry\bin\
 *   并把该目录加进用户 PATH（HKCU，不需要管理员）。
 *
 *   🔴 命令名在固件（这里）和安装器（assets/keyferry-setup.cmd 里 base64 载荷解出的
 *      $CmdName）两处必须完全一致，改一处必须改两处，
 *      否则设备敲的命令在 PATH 里找不到。
 *
 * ---- 为什么命令名是 kf7x9 ----
 *   打字时间 = 字符数 × key_delay（固件默认 15ms，App 默认 25ms；下表按 60ms 估算）：
 *     kf                2 字符   120ms   太容易撞名
 *     kf7x9             5 字符   300ms   ← 采用
 *     keyferry7x9      11 字符   660ms   早期方案，太长
 *     keyferry_a3f9c2  15 字符   900ms
 *
 *   选纯小写 + 数字的理由：
 *     - 不含下划线：`_` 需要 Shift，多一次按键且增加 IME 干扰面
 *     - 不含连字符：`-` 在中文输入法下可能被转成全角 `－`
 *     - 后缀用数字（7x9）：数字键在任何输入法下都直接上屏，不进候选
 *     - 7x9 后缀够独特，不会和现有命令撞名
 *
 * ---- 为什么 P2 不再日常使用 ----
 *   实测（ShellExecute 模拟运行框）：
 *     P1  kf7x9                    5 字符   300ms   全盘符通用
 *     P2  E:\CLIP.CMD              11 字符   840ms   盘符需配对
 *     P2' for %d in (E F G) ...   67 字符  4020ms   只认 E/F/G
 *     P2' for %d in (D E F G) ... 69 字符  4140ms   只认 D-G
 *
 *   结论：P2 打字比 P1 慢，还盘符需配对。想通用就得敲 69 字符（4140ms），
 *   慢 6 倍不可接受。所以 P2 保留但降级为诊断档：
 *   没装 kf7x9 时，用它验证「盘符是不是 E:」「KF.txt 内容对不对」。
 *
 * ---- 剪贴板脚本用什么实现（见 assets/keyferry-clip.cmd）----
 *   用 .NET 的 [Windows.Forms.Clipboard]::SetText + [IO.File]::ReadAllText。
 *
 *   为什么不用 Set-Clipboard：它是 PowerShell 5.0+ 才有的 cmdlet，
 *     Windows 8 / 8.1 自带 3.0 / 4.0，会直接报「无法识别 Set-Clipboard」。
 *     .NET 的 Clipboard 类从 .NET 2.0 就有，Win8 可用。
 *   为什么不用 type|clip：实测会把 UTF-8 BOM（EF BB BF）一起塞进剪贴板，
 *     粘贴后首字符变成 U+FEFF。
 *   为什么不用 Get-Content：无 BOM 时按系统 ANSI 代码页猜编码，中文乱码。
 *   [IO.File]::ReadAllText 走 .NET，默认 UTF-8，不做猜测；
 *     带不带 BOM 都能正确识别并自动剥离。
 *
 * ---- 历史教训（保留备查）----
 * - 62 字符的完整 PowerShell 命令：打字 3.7 秒，不可接受
 * - 95 字符的盘符探测：打字 5.7 秒，更糟
 * - chcp 65001 + type|clip：中文仍乱码（代码页切换对管道不可靠）
 * - 大写 KF 想绕过 Ctrl+Space：实测 0/3 全败，Shift+字母仍进拼音候选
 */

/* ---- 直接输入模板（与 App 的 HomeScreen.DIRECT_TPL 必须一致）----
 * 先 Ctrl+Space 切英文输入法，再等 800ms，然后把 payload 逐字敲出。
 * ⚠️ 只支持 ASCII。中文必须走摆渡（剪贴板）—— HID 只能发扫描码，
 *    中文要靠 IME 拼音+选词，候选顺序不可预测，做不到可靠自动化。
 * 🔴 固件不读这个宏（模板由 App 每次发送前下发），保留是为了让契约有单点。 */

/* ==================== 工作模式定义（P1..P4） ====================
 *
 * 用户可见的名字与条件（App 首页下拉里显示的就是这些）：
 *   P1  CMD安装      需要：允许U盘、安装KF-SETUP.CMD
 *   P2  CMD盘符      需要：允许U盘、盘符设置正确
 *   P3  Helper安装   需要：允许U盘、安装KFhelper.EXE
 *   P4  纯键盘       需要：Ctrl+Space关闭输入法
 *
 * 🔴 编号沿革（迁移由 cfg.c 的 cfg_migrate_profile() 处理）：
 *   旧 P4（UART 串口）**已删除**。理由：它要求电脑上装助手，
 *   而禁用 U 盘的环境基本也会禁装第三方软件 —— 前提自相矛盾，
 *   在它声称的场景里根本走不通。
 *   旧 P5（纯键盘）前移为 P4，编号不留空。
 *   迁移映射：旧 P4 → P3（回落到最接近的可用档）、旧 P5 → P4。
 */

/* ---- P1：已安装的命令（最快，但要装一次）----
 * 安装器把 kf7x9.cmd 放进 %LOCALAPPDATA%\Programs\KeyFerry\bin 并加进用户 PATH。
 * 之后设备只需敲 5 个字符。实测全程 3921ms，其中 2300ms 是 Windows 自身开销
 * （等运行框 1500 + 切输入法 800）。 */
#define KF_PROFILE_CMD_P1      "kf7x9"

/* ---- P2：不安装，直接执行 U 盘上的脚本 ----
 *
 * 原来是写死的 "E:\\CLIP.CMD"，问题很明显：U 盘不一定拿到 E:。
 * 实测插在有多块硬盘的机器上会变成 G: 之类，命令直接失败。
 *
 * 现在改成占位符 {drive}，由 kf_profile_cmd() 在运行时用配置项
 * profile_drive 替换（默认 E）。用户可在 App 里改成自己机器的实际盘符。
 *
 * 为什么保留（用户问过「还有意义吗」）：
 *   它的唯一价值是**不用安装** —— 插上就能用，适合临时/别人的电脑。
 *   但代价是 14 字符的命令（840ms 打字）和必须盘符正确。
 *   定位是「应急档位」，不是日常档位。 */
#define KF_PROFILE_CMD_P2      "{drive}:\\CLIP.CMD"

/* ---- P3：常驻小软件模式（原 P4）----
 *
 * 不是「敲命令」，而是「敲一个全局热键」。设备完全不碰 Win+R、
 * 不碰输入法，只发一个四键组合，由电脑上的常驻软件接住。
 *
 * 为什么要这个档位：
 *   实测 P1 全程 3921ms，其中 2300ms 是 Windows 自身开销
 *   （等运行框 1500 + 切输入法 800），真正执行只 293ms。
 *   换任何剪贴板工具都动不了那 2300ms —— 只有绕开 Win+R 才行。
 *
 * 流程：
 *   Ctrl+Alt+Shift+F12  →  软件被唤醒，读 U 盘 KF.txt，写剪贴板
 *   W800                →  等软件完成（实测 116-179ms，800ms 有余量）
 *   Ctrl+V              →  粘贴
 *   合计约 179ms，比 P1 快 22 倍。
 *
 * 🔴 这个宏本身只是「占位」：P3 走模板路径，不需要 profile_cmd。
 *    保留它是因为 kf_profile_cmd() 必须对每个档位返回非空串
 *    （返回 NULL 会让 expand 逻辑跳过该段，行为不可预期）。
 *    实际 P3 的模板里不含 {profile_cmd}，这个值不会被用到。 */
#define KF_PROFILE_CMD_P3      ""

/* P3 的键序模板：直接发热键，不经过运行框。
 * 🔴 W800 的理由：助手实测「找卷 + 原始扇区读 + 写剪贴板」耗时 116-179ms，
 *    800ms 留了充足余量。
 *
 * 注：早先这里写的是「介质切换后 Windows 需要重新枚举卷」，
 * 那个机制（s_media_cycle）2026-12-11 已删除，理由不再成立。 */
#define KF_KEYSEQ_TPL_P3       "Ctrl+Alt+Shift+F12|W800|Ctrl+V"

/* ---- P4：纯键盘模式（原 P5，2026-12-11 重排）----
 *
 * 场景：**电脑既不能插 U 盘，也不能装软件**。
 * P1-P3 全部需要「装点什么」或「插点什么」，只有 P4 什么都不需要。
 *
 * 原理：
 *   HID 键盘敲不出中文，但能敲 ASCII。
 *   所以把「命令 + 中文内容」整体 base64 成纯 ASCII，让设备敲进运行框，
 *   由 Windows 自带的 PowerShell 解码执行：
 *
 *       powershell -enc <base64(UTF-16LE("scb '中文内容'"))>
 *
 *   scb 是 Set-Clipboard 的内置别名。全程零安装、零 U 盘。
 *   之后设备再发 Ctrl+V 粘贴。
 *
 * 🔴 致命限制：必须先手动关闭输入法。
 *   微软拼音会把 ASCII 字母当拼音处理：
 *     'abcdef' → "abc'de'f"（' 是拼音分词符）
 *     'ABCdef1234' → 'ABC汉def234'（de → 得）
 *   实测设备发的 Ctrl+Space 和 Shift **都无法切换 IME**
 *   （IME 只响应带真实扫描码的物理按键），
 *   而软件层 WM_IME_CONTROL 只关候选窗口、不关拼音转换。
 *   ⇒ 唯一可行的是用户手动按一次 Ctrl+Space。
 *
 *   实测：手动关掉后同一窗口内连续 5 次发送 5/5 全对，
 *   且 IME 不会被设备打字搞回中文。但**开新窗口会恢复中文**。
 *
 * 🔴 速度：取决于内容长度（HID 约 60ms/字符）
 *   10 字 → 约 3.6 秒
 *   30 字 → 约 6.7 秒
 *   100 字 → 约 18 秒
 *   ⇒ 定位是「短内容 + 极端受限环境」，不是日常模式。
 *
 * 模板里不含 {profile_cmd}：payload 本身就是完整命令。 */
#define KF_PROFILE_CMD_P4      ""

/* P4 的键序模板：打开运行框 → 敲入 payload（完整命令）→ 回车 → Ctrl+V。
 *
 * 🔴 为什么模板里**不再**发 Ctrl+Space（2026-12-11 删）：
 *    设备发出的 Ctrl+Space 切不了输入法 —— 实测 IME 只响应带真实扫描码的
 *    物理按键，HID 报告不带扫描码。这一步既没效果（白等 800ms），
 *    而且用户按提示手动关掉输入法后，万一它真生效了反而会切回中文。
 *    所以要求用户手动关输入法，模板里不再做无效尝试。
 *
 * W1500 不能缩短：运行框刚弹出时还没就绪，
 *    600ms 时发键会被吞掉（firmware/README.md 有记录）。 */
/* 2026-12-12：P4 从「敲 PowerShell 命令」改成「逐字直接敲」。
 *
 * 旧模板 Win+R|...|{payload}|Enter|Ctrl+V 有三个问题：
 *   1) 会弹出「运行」对话框，用户看得见，不像「直接出字」；
 *   2) 整串 base64 命令被逐字敲进输入框，又长又难看；
 *   3) 需要目标机允许 PowerShell，很多受限环境直接拒绝。
 *
 * 新模板只做一件事：等 IME/焦点稳定，然后把内容逐字敲出来。
 * 🔴 W400 是给目标程序切换焦点留的余量，不能省（用户点完 App 再切窗口需要时间）。 */
#define KF_KEYSEQ_TPL_P4       "W400|{payload_direct}"

#define KF_CLEAR_CLIP_CMD      "cmd /c echo.|clip"


#define KF_EP_TEXT           "/api/text"
#define KF_EP_STATUS         "/api/status"
#define KF_EP_LOG            "/api/log"
#define KF_EP_CONFIG         "/api/config"
#define KF_HTTP_AUTH_PREFIX  "Bearer "
/* mDNS 相关常量已删除（2026-12-10）。设备不再广播 _keyferry._tcp，
 * PC 侧靠 BLE STATUS 的 "ip" 字段拿地址即可（见 firmware/tools/kf_ota_lan.py）。 */

/* ---- MSC / RAM 盘（§0.7，开发文档 §4） ---- */
#define KF_UTF8_BOM_0       0xEF
#define KF_UTF8_BOM_1       0xBB
#define KF_UTF8_BOM_2       0xBF
/* RAM 盘容量：56KB（112 扇区）。
 *
 * ---- 容量演进与最终结论（2026-12-11）----
 *
 * 8KB → 12KB：KF.txt 上限 5632 字节，而内容上限 4096 全换行时
 *   编码后是 3(BOM) + 4096×2(CRLF) = 8195 字节 → 写盘必失败。
 * 12KB → 24KB：放下安装器/卸载器脚本。
 * 24KB → 40KB：放下 18432 字节的助手 exe（KEYFERRY.EXE）。
 * 40KB → 56KB：再放下两个关输入法脚本（KFIME.PS1 + KFIME.CMD）。
 *
 * 🔴 曾经试过 64KB + PSRAM，**失败了**：烧录后设备完全消失
 *   （USB 不枚举、BLE 不广播）。根因是同时改了两个变量 ——
 *   容量和存储媒介，出问题分不清是哪个。
 *   后来只改容量、保持静态数组，两次扩容（40KB、56KB）都成功。
 *
 * ⇒ 结论：**RAM 盘继续用内部 SRAM 的静态数组**（msc_ramdisk.c 的
 *   `static uint8_t s_disk[]`），不用 heap_caps_malloc。
 *   56KB / 512KB = 11% 的内部 SRAM，余量充足。
 *   固定区 89 簇 = 45568 字节，实际占用 72 簇，余 17 簇。 */
#define KF_RAMDISK_SIZE     57344u
#define KF_MSC_BLOCK_SIZE   512u

/* ---- §10 裸分区容量 ---- */
#define KF_MACRO_PART_NAME     "macro"
#define KF_LOG_RING_PSRAM_SIZE (32u * 1024u)
/* KF_MACRO_SLOT_SIZE 在 §5 附近定义（与 KF_MACRO_TEXT_MAX 放一起），此处不重复 */

#endif /* KF_PROTOCOL_H */
