package com.keyferry.app.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.doublePreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

/**
 * 当前配置 schema 版本。
 *
 * 1 = 最初（P1 / P2 / P4 热键助手 / P5 UART）
 * 2 = 第一次重排（P1 / P2 / P3 热键 / P4 UART / P5 纯键盘）
 * 3 = 删除 UART（P1 / P2 / P3 Helper运行 / P4 纯键盘）
 * 4 = 按键间隔默认 60 → 25（只改「还是旧默认值」的情况）
 * 5 = 按键间隔默认 25 → 15
 * 6 = 工作模式默认 P1→P4、LED 32→0、配色 brand→lake
 * 7 = 换行方式默认 enter → shift_enter（聊天框里回车=发送，Shift+回车更安全）
 *
 * 放在文件级而不是 companion object 里，因为 Settings 类里
 * 已有的 DEFAULT_* 常量都在类内，companion 插在中间会打乱作用域。
 */
private const val SCHEMA_CURRENT = 7

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore("keyferry_settings")

/** 设置键名与协议规范 §4 逐字一致，与固件 NVS 同名。
 * 🔴 刻意不放：UTF-8 BOM 开关、日志正文开关、ESP32 AP 链路、便携包路径。 */
class Settings(private val context: Context) {

    private object Keys {
        val PROFILE = stringPreferencesKey("profile")
        /**
         * 配置 schema 版本。用来判断「档位编号是旧的还是新的」。
         *
         * 🔴 为什么需要它：
         *   档位重排后（P3 空缺填上，P4→P3、P5→P4）。
         *   但 P4/P5 在新旧两版里**都存在**，光看值无法区分
         *   「旧版 P4 = 热键助手」和「新版 P4 = UART」。
         *   所以必须有一个版本标记，否则会重复迁移或漏迁移。
         */
        val SCHEMA = intPreferencesKey("cfg_schema")
        // P2 档位用的盘符（1..26 = A..Z）。只在选 P2 时有意义。
        val PROFILE_DRIVE = intPreferencesKey("profile_drive")
        val KEY_DELAY = intPreferencesKey("key_delay")
        val MAX_LEN = intPreferencesKey("max_len")
        val LED = intPreferencesKey("led")
        /** U 盘（MSC）开关。关掉后 Windows 里不出现盘符，P1/P2/P3 不可用。 */
        val USB_MSC = booleanPreferencesKey("usb_msc")
        /** 直接输入模式的 Alt 码编码：gbk / ucs / off。 */
        val ALT_ENC = stringPreferencesKey("alt_enc")

        // 外观：只影响本机界面，不下发设备，所以和上面那批协议键分开命名。
        val THEME_PALETTE = stringPreferencesKey("theme_palette")
        val THEME_MODE = stringPreferencesKey("theme_mode")
        val THEME_DYNAMIC = booleanPreferencesKey("theme_dynamic")
        // 访问控制密钥（App 级，存本机；与设备 ctrl_key 对应）。
        val CTRL_KEY = stringPreferencesKey("ctrl_key")
        // WiFi 配网凭据 + 开关（仅用于给 ESP32 配网/烧录）。
        val WIFI_SSID = stringPreferencesKey("wifi_ssid")
        val WIFI_PASS = stringPreferencesKey("wifi_pass")
        val WIFI_EN = booleanPreferencesKey("wifi_en")
        // 换行方式：enter / shift_enter。
        val NEWLINE_MODE = stringPreferencesKey("newline_mode")
        val SPECIAL_DELAY = intPreferencesKey("special_delay")
        // WebDAV 备份目标；密码按用户选择保存在本机，备份文件本身另用备份密码加密。
        val WEBDAV_URL = stringPreferencesKey("webdav_url")
        val WEBDAV_USER = stringPreferencesKey("webdav_user")
        val WEBDAV_PASS = stringPreferencesKey("webdav_pass")
    }

    /**
     * 一次性把老档位编号迁到新编号。
     *
     * 在 init 里启动，异步完成。迁移期间 [profile] 流用
     * [migrateProfileName] 做兜底转换，所以 UI 不会看到错误值。
     *
     * 🔴 每段迁移都带自己的版本条件（schema < 3 / schema < 4），
     *    所以升级到新版本时**不会重跑老迁移**。
     *    一把梭写成 schema < SCHEMA_CURRENT 会把用户当前的档位改坏。
     */
    private fun migrateProfileSchema() {
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        scope.launch {
            try {
                context.dataStore.edit { prefs ->
                    val schema = prefs[Keys.SCHEMA] ?: 1

                    // 🔴 按版本区间分段，每段只做自己那一版的事。
                    //    不能写成「schema < SCHEMA_CURRENT 就全做一遍」——
                    //    那样每升一次版本，老迁移都会重跑，把用户当前的选择改坏。
                    //    （例如 schema 3→4 时重跑会把纯键盘 P4 又转成 Helper P3。）

                    // --- v2 → v3：档位编号重排（旧 P4 热键→P3，旧 P5 UART→P4）---
                    if (schema < 3) {
                        when (prefs[Keys.PROFILE]) {
                            "P4" -> prefs[Keys.PROFILE] = "P3"
                            "P5" -> prefs[Keys.PROFILE] = "P4"
                        }
                    }

                    // --- v3 → v4：按键间隔默认值 60 → 25 ---
                    //    只改「还是旧默认值」的情况；用户手调过的值不动。
                    if (schema < 4 && prefs[Keys.KEY_DELAY] == 60) {
                        prefs[Keys.KEY_DELAY] = 25
                    }
                    // --- v4 → v5：按键间隔默认 25 → 15（提速）。只降「还是旧默认 25」的，手调过的不动 ---
                    if (schema < 5 && prefs[Keys.KEY_DELAY] == 25) {
                        prefs[Keys.KEY_DELAY] = 15
                    }

                    // --- v5 → v6：三个默认值调整 ---
                    //   只改「还是旧默认值」的项，用户手调过的一律不动。
                    //   工作模式 P1 → P4（直接输入，零安装）；LED 32 → 0（默认不亮）；配色 brand → lake（青碧）。
                    if (schema < 6) {
                        if (prefs[Keys.PROFILE] == "P1") prefs[Keys.PROFILE] = "P4"
                        if (prefs[Keys.LED] == 32) prefs[Keys.LED] = 0
                        if (prefs[Keys.THEME_PALETTE] == "brand") prefs[Keys.THEME_PALETTE] = "lake"
                    }

                    // --- v6 → v7：换行方式默认 enter → shift_enter ---
                    //   只改「还是旧默认 enter」的；手调成 shift/ctrl/alt 的不动。
                    //   从未设置过的（null）本来就跟随默认值，无需迁移即得新默认。
                    if (schema < 7 && prefs[Keys.NEWLINE_MODE] == "enter") {
                        prefs[Keys.NEWLINE_MODE] = "shift_enter"
                    }

                    prefs[Keys.SCHEMA] = SCHEMA_CURRENT
                }
            } catch (_: Exception) {
                // 迁移失败不阻断使用：读取端还有 migrateProfileName 兜底
            }
        }
    }

    init {
        migrateProfileSchema()
    }

    /**
     * 档位。读取时先看 schema：
     *   schema < 3（还没做过档位重排）→ 按旧编号解释，转成新编号
     *   schema >= 3（已迁移）→ 直接用
     *
     * 🔴 为什么读取端也要转换（明明 init 里已经迁移）：
     *    迁移是异步的，首帧可能读到还没迁移的旧值。
     *    这里做同步转换，保证 UI 从一开始就显示正确的档位。
     */
    val profile: Flow<String> = context.dataStore.data.map { prefs ->
        val name = prefs[Keys.PROFILE] ?: DEFAULT_PROFILE
        val schema = prefs[Keys.SCHEMA] ?: 1
        if (schema >= 3) name else migrateProfileName(name)
    }

    /** P2 档位用的盘符，1..26 对应 A..Z。默认 5 = E。 */
    val profileDrive: Flow<Int> =
        context.dataStore.data.map { it[Keys.PROFILE_DRIVE] ?: DEFAULT_PROFILE_DRIVE }
    val keyDelay: Flow<Int> = context.dataStore.data.map { it[Keys.KEY_DELAY] ?: DEFAULT_KEY_DELAY }
    val maxLen: Flow<Int> = context.dataStore.data.map { it[Keys.MAX_LEN] ?: DEFAULT_MAX_LEN }
    val led: Flow<Int> = context.dataStore.data.map { it[Keys.LED] ?: DEFAULT_LED }

    /** U 盘是否挂载。默认挂载（与旧行为一致）。 */
    val usbMsc: Flow<Boolean> =
        context.dataStore.data.map { it[Keys.USB_MSC] ?: DEFAULT_USB_MSC }

    /** 直接输入的 Alt 码编码方式。 */
    val altEnc: Flow<String> =
        context.dataStore.data.map { it[Keys.ALT_ENC] ?: DEFAULT_ALT_ENC }

    // 外观三件套。MainActivity 直接 collectAsState 这三个流喂给 KeyFerryTheme，
    // 所以设置页写完立刻重组，不需要重启 App。
    val themePalette: Flow<String> = context.dataStore.data.map { it[Keys.THEME_PALETTE] ?: DEFAULT_THEME_PALETTE }
    val themeMode: Flow<String> = context.dataStore.data.map { it[Keys.THEME_MODE] ?: DEFAULT_THEME_MODE }
    val themeDynamic: Flow<Boolean> = context.dataStore.data.map { it[Keys.THEME_DYNAMIC] ?: DEFAULT_THEME_DYNAMIC }
    val ctrlKey: Flow<String> = context.dataStore.data.map { it[Keys.CTRL_KEY] ?: "" }
    val wifiSsid: Flow<String> = context.dataStore.data.map { it[Keys.WIFI_SSID] ?: "" }
    val wifiPass: Flow<String> = context.dataStore.data.map { it[Keys.WIFI_PASS] ?: "" }
    val wifiEn: Flow<Boolean> = context.dataStore.data.map { it[Keys.WIFI_EN] ?: false }
    val newlineMode: Flow<String> = context.dataStore.data.map { it[Keys.NEWLINE_MODE] ?: DEFAULT_NEWLINE_MODE }
    val specialDelay: Flow<Int> = context.dataStore.data.map { it[Keys.SPECIAL_DELAY] ?: DEFAULT_SPECIAL_DELAY }
    val webdavUrl: Flow<String> = context.dataStore.data.map { it[Keys.WEBDAV_URL] ?: "" }
    val webdavUser: Flow<String> = context.dataStore.data.map { it[Keys.WEBDAV_USER] ?: "" }
    val webdavPass: Flow<String> = context.dataStore.data.map { it[Keys.WEBDAV_PASS] ?: "" }

    /** 写方法：设置页 UI 不再用 remember 假状态，切页不丢。 */
    suspend fun setString(key: String, value: String) {
        context.dataStore.edit { it[stringPreferencesKey(key)] = value }
    }

    suspend fun setInt(key: String, value: Int) {
        context.dataStore.edit { it[intPreferencesKey(key)] = value }
    }

    suspend fun setBool(key: String, value: Boolean) {
        context.dataStore.edit { it[booleanPreferencesKey(key)] = value }
    }

    suspend fun resetToDefaults() {
        context.dataStore.edit { prefs ->
            // 🔴 不能直接 clear()：会把 cfg_schema 清掉，下次冷启动又跑一遍档位迁移，
            //    把用户重置后选的模式改坏。所以只清「用户可改」的键，schema 原样保留。
            val schema = prefs[Keys.SCHEMA]
            prefs.clear()
            if (schema != null) prefs[Keys.SCHEMA] = schema
        }
    }

    /** 备份用：一次读取全部设置（含凭据，备份文件由用户另设的密码加密）。 */
    suspend fun snapshot(): Map<String, Any?> =
        context.dataStore.data.first().asMap().mapKeys { it.key.name }

    /** 恢复用：清空后按备份内容写入；只写 DataStore 支持的类型。
     * 旧备份可能没有 cfg_schema，此时保留当前值，避免冷启动重跑档位迁移把恢复好的设置改坏。 */
    suspend fun restore(values: Map<String, Any?>) {
        context.dataStore.edit { prefs ->
            val currentSchema = prefs[Keys.SCHEMA]
            prefs.clear()
            for ((name, value) in values) {
                when (value) {
                    is String -> prefs[stringPreferencesKey(name)] = value
                    is Boolean -> prefs[booleanPreferencesKey(name)] = value
                    is Int -> prefs[intPreferencesKey(name)] = value
                    is Long -> prefs[longPreferencesKey(name)] = value
                    is Float -> prefs[floatPreferencesKey(name)] = value
                    is Double -> prefs[doublePreferencesKey(name)] = value
                }
            }
            if (prefs[Keys.SCHEMA] == null && currentSchema != null) {
                prefs[Keys.SCHEMA] = currentSchema
            }
        }
    }

    companion object {
        /* 默认档位：直接输入（P4），零安装、不依赖 U 盘或助手。
         * 值须与固件 protocol.h 的档位编号一致。 */
        const val DEFAULT_PROFILE = "P4"   // 直接输入

    /**
     * 旧档位编号 → 新档位编号。
     *
     * 旧：P1、P2、（P3 空缺）、P4 热键助手、P5 UART
     * 新：P1、P2、P3 热键助手、P4 UART、P5 纯键盘
     *
     * 映射：P4 → P3，P5 → P4。P1/P2/P3 原样返回。
     *
     * 只在 schema < 2 时调用。schema >= 2 的 P4/P5 已是新编号，不能转。
     */
    fun migrateProfileName(name: String): String = when (name) {
        // UART 模式已删除（前提自相矛盾：它要求装助手，
        // 而禁用 U 盘的环境基本也禁装第三方软件）。
        // 老 P4 回落到最接近的可用模式。
        "P4" -> "P3"
        // 老 P5（纯键盘）前移补位
        "P5" -> "P4"
        else -> name
    }

    /** P2 默认盘符：5 = E。与固件 KF_DEFAULT_PROFILE_DRIVE 保持一致。 */
    const val DEFAULT_PROFILE_DRIVE = 5
        /* 🔴 必须与固件 protocol.h 的 KF_KEYSEQ_TPL_DEFAULT 保持一致。
         *
         * 模板要点：
         *   - W1500：运行框弹出 + IME 就绪需要时间，600ms 时 Ctrl+Space 会被丢
         *   - Ctrl+Space：切英文输入法，否则命令里的字母被 IME 当拼音
         *   - W800：等输入法切换生效
         *   - W1200：等命令执行完。档位命令用
         *     `powershell [IO.File]::ReadAllText(...)|scb`，
         *     PowerShell 启动约 340ms + 剪贴板写入，1200ms 余量充足
         *   - 不含 Alt+F4：不打开任何窗口，无需关闭 */
        const val DEFAULT_KEYSEQ_TPL =
            "Win+R|W1500|Ctrl+Space|W800|{profile_cmd}|Enter|W1200|Ctrl+V"
        /**
     * P3（热键唤醒常驻助手）的模板。
     *
     * 设备只发一个四键组合，不碰 Win+R、不碰输入法。
     * 电脑上的助手接住热键后读 U 盘 KF.txt、写剪贴板，设备再 Ctrl+V。
     *
 * 🔴 W800 不能缩短：W400 时会读到上一次发送的内容 ——
     *    U 盘介质切换后 Windows 需要时间重新枚举卷，
     *    W400 时卷还没挂回来，助手读到的是缓存里的旧文件。
     */
    const val KEYSEQ_TPL_P3 = "Ctrl+Alt+Shift+F12|W800|Ctrl+V"

    /**
     * 纯键盘模式的模板 —— 直接输入。
     *
     * 模板不敲 PowerShell 命令，只做一件事：等焦点稳定，然后把内容逐字敲出来。
     * 中文走 Alt+小键盘十进制码（见 DirectTypist）。
     *
     * 🔴 必须与固件 protocol.h 的 KF_KEYSEQ_TPL_P4 保持一致。
     * 🔴 W400 是给目标程序切换焦点留的余量，不能省。
     */
    const val KEYSEQ_TPL_P4 = "W400|{payload_direct}"

    /** U 盘（MSC）开关默认值。true = 挂载，与旧行为一致。 */
    const val DEFAULT_USB_MSC = true

    /** Alt 码编码默认值。见 [com.keyferry.app.encode.AltEncoding]。 */
    const val DEFAULT_ALT_ENC = "gbk"
    const val DEFAULT_NEWLINE_MODE = "shift_enter"
    const val DEFAULT_SPECIAL_DELAY = 60

    const val DEFAULT_KEY_DELAY = 5
        const val DEFAULT_MAX_LEN = 8192
        const val DEFAULT_LED = 0          // 亮度默认 0（不亮，省电不扰人）

        /* 外观默认值。🔴 两个字符串键必须和 ui/theme/ThemePalettes.kt 里的枚举 key
         * 一致；对不上也不会崩（fromKey 会回落到默认方案），只是选择会「跳回」默认，
         * 排查时先怀疑这里。 */
        const val DEFAULT_THEME_PALETTE = "lake"   // 青碧（默认配色）
        const val DEFAULT_THEME_MODE = "system"
        /* 🔴 壁纸取色默认关，三个理由：
         * 1) 这个设置页卖的是「选一套配色」。Android 12+ 若默认跟随壁纸，
         *    用户点六套方案里的任意一个都看不到变化，会以为功能坏了；
         * 2) 品牌紫是这个 App 的识别色，默认状态先像 KeyFerry；
         * 3) 关掉后所有机型（含 Android 11 及以下）行为一致，排查少一个变量。
         * 想要壁纸取色的人在外观页打开即可，开关旁边写清了它会盖过方案选择。
         * 升级后默认状态为品牌紫，需要壁纸取色时在外观页重新开启。 */
        const val DEFAULT_THEME_DYNAMIC = false
    }
}
