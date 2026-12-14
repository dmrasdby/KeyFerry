package com.keyferry.app.encode

/**
 * 直接输入编码器：把用户文本编成「固件能逐字敲」的指令流。
 *
 * 指令流（纯 ASCII，与固件 keyseq.c 的 keyseq_send_direct 一一对应）：
 *  - 可打印 ASCII (0x20..0x7E)  → 原样出现
 *  - 非 ASCII 字符              → `\u0001` + 十进制码 + `\u0002`
 *  - 换行 `\n`                  → `\u0003`
 *
 * 🔴 为什么编码放在 App 而不是固件：
 *    码表放固件要大几 KB flash，而且改一次编码方式就得重烧设备。放 App 里用
 *    `String.toByteArray(charset(...))` 就行，换模式只改一个设置项，固件完全不用动。
 *
 * 🔴 Alt 码的本质（这决定了「编码」有哪些选项）：
 *    Windows 的 Alt+数字 把这个十进制数当成**目标机当前系统代码页**里的一个
 *    16 位码（双字节）。所以「编码」其实就是「目标机用哪个代码页」：
 *      · 简体 Windows = GBK(936)       → 我 = CE D2 = 52946
 *      · 繁体 Windows = BIG5(950)      → 我 = A7DA = 42970
 *      · 现代应用（微信/钉钉/Electron）按 **Unicode 十进制** 解释 → 我 = U+6211 = 25105
 *    同一个字三种数字不同。**没有一种编码能同时对所有程序正确** —— 这是 Alt 码
 *    的先天限制，不是实现缺陷。所以做成可选项，默认 GBK（简体原生程序最多）。
 */
enum class AltEncoding(
    /** 存进配置的值。 */
    val key: String,
    /** 显示名。 */
    val label: String,
    /** 一句话说明适合哪些程序。 */
    val hint: String,
    /** 目标代码页 charset；null = 用 Unicode 十进制（不做字节转换）。 */
    val charset: String?,
) {
    /** 简体：系统代码页 GBK(936)。记事本 / Word / 多数简体原生程序。 */
    GBK("gbk", "GBK 简体", "记事本、Word、多数简体程序", "GBK"),

    /** 繁体：系统代码页 BIG5(950)。繁体中文 Windows 的原生程序。 */
    BIG5("big5", "BIG5 繁体", "繁体中文 Windows 程序", "Big5"),

    /** Unicode 十进制。微信 / 钉钉 / Electron 等按 Unicode 解释的应用。 */
    UCS("ucs", "Unicode", "微信、钉钉、部分新程序", null),
    ;

    companion object {
        val DEFAULT = GBK
        fun fromKey(key: String?): AltEncoding =
            entries.firstOrNull { it.key == key } ?: DEFAULT
    }
}

object DirectTypist {

    /** 指令流里用于包住 Alt 码的定界符，必须与固件 keyseq_send_direct 一致。 */
    private const val ALT_START = '\u0001'
    private const val ALT_END = '\u0002'
    private const val NEWLINE = '\u0003'
    /** 特殊按键/组合键：`\u0004` + 名字 + `\u0002`。 */
    private const val SPECIAL = '\u0004'

    /** 组合键修饰键（顺序即显示顺序）。 */
    val MODIFIERS = listOf("Ctrl", "Shift", "Alt", "Win")

    /** 单键（不含字母数字）。 */
    val NAMED_KEYS: List<String> =
        listOf("Tab", "Enter", "Esc", "Backspace", "Delete", "Space") + (1..12).map { "F$it" }

    val LETTER_KEYS: List<String> = ('A'..'Z').map { it.toString() }
    val DIGIT_KEYS: List<String> = (0..9).map { it.toString() }

    private val KEY_SET: Set<String> = (NAMED_KEYS + LETTER_KEYS + DIGIT_KEYS).toSet()

    /** 是否合法的特殊键令牌名（单键 / 单修饰键 / 修饰+主键组合）。 */
    fun isSpecialToken(name: String): Boolean {
        if (name.isEmpty() || name.length > 24) return false
        val parts = name.split('+')
        if (parts.isEmpty() || parts.any { it.isEmpty() }) return false
        val key = parts.last()
        val mods = parts.dropLast(1)
        if (mods.any { it !in MODIFIERS }) return false
        if (parts.size == 1) return key in KEY_SET || key in MODIFIERS
        return key in KEY_SET
    }

    fun encode(text: String, enc: AltEncoding, maxLen: Int = 8192): String? {
        if (text.isEmpty()) return ""
        val sb = StringBuilder(text.length * 2)
        val plain = StringBuilder()
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            if (ch == '{') {
                val close = text.indexOf('}', i + 1)
                if (close in (i + 2) until (i + 26)) {
                    val name = text.substring(i + 1, close)
                    if (isSpecialToken(name)) {
                        if (!appendPlain(plain.toString(), enc, sb, maxLen)) return null
                        plain.setLength(0)
                        sb.append(SPECIAL).append(name).append(ALT_END)
                        if (sb.length > maxLen) return null
                        i = close + 1
                        continue
                    }
                }
            }
            plain.append(ch)
            i++
        }
        if (!appendPlain(plain.toString(), enc, sb, maxLen)) return null
        return sb.toString()
    }

    /** 纯文本段按编码规则追加到 sb；超限/无法编码返回 false。 */
    private fun appendPlain(text: String, enc: AltEncoding, sb: StringBuilder, maxLen: Int): Boolean {
        if (text.isEmpty()) return true
        if (enc.charset != null) {
            val bytes = runCatching { text.toByteArray(charset(enc.charset)) }.getOrNull() ?: return false
            var i = 0
            while (i < bytes.size) {
                val b = bytes[i].toInt() and 0xFF
                if (b < 0x80) {
                    when (b) {
                        0x0A -> sb.append(NEWLINE)
                        0x0D -> { }
                        in 0x20..0x7E -> sb.append(b.toChar())
                        else -> { }
                    }
                    i += 1
                } else if (b == 0x80) {
                    /* 🔴 CP936(GBK) 里欧元 € 是**单字节 0x80**，不是双字节首字节。
                     * 若按双字节处理，会把紧随其后的字节（常见是换行 0x0A）吞掉，
                     * 导致换行丢失、并与后一字节拼成一个错误 Alt 码。
                     * 这里按单字节处理：Alt+128 → CP936 的 0x80 → €。 */
                    sb.append(ALT_START).append(128).append(ALT_END)
                    i += 1
                } else {
                    if (i + 1 >= bytes.size) break
                    val b2 = bytes[i + 1].toInt() and 0xFF
                    sb.append(ALT_START).append((b shl 8) or b2).append(ALT_END)
                    i += 2
                }
                if (sb.length > maxLen) return false
            }
            return true
        }
        var idx = 0
        while (idx < text.length) {
            val cp = text.codePointAt(idx)
            val cc = Character.charCount(cp)
            when {
                cp == '\n'.code -> sb.append(NEWLINE)
                cp == '\r'.code -> { }
                cp in 0x20..0x7E -> sb.append(cp.toChar())
                else -> sb.append(ALT_START).append(cp).append(ALT_END)
            }
            idx += cc
            if (sb.length > maxLen) return false
        }
        return true
    }

    /**
     * 估算一段指令流大约需要多少次 HID 按键（仅供单测/性能参考，不参与发送）。
     *   · 可打印 ASCII     → 1 次
     *   · Alt 码 `\x01<数字>\x02` → 1(Alt) + 数字位数
     *   · 特殊键 `\x04<名>\x02`   → 1 次组合键
     *   · 换行 `\x03`      → 1 次
     */
    fun estimateKeystrokes(stream: String): Int {
        var n = 0
        var i = 0
        while (i < stream.length) {
            when (stream[i]) {
                ALT_START -> {
                    var j = i + 1
                    var digits = 0
                    while (j < stream.length && stream[j] != ALT_END) {
                        if (stream[j] in '0'..'9') digits++
                        j++
                    }
                    n += 1 + digits
                    i = j + 1
                }
                SPECIAL -> {
                    var j = i + 1
                    while (j < stream.length && stream[j] != ALT_END) j++
                    n += 1
                    i = j + 1
                }
                else -> { n += 1; i++ }
            }
        }
        return n
    }

}
