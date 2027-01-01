package com.keyferry.app.encode

/**
 * VUC 编码器：把文本编成「微软拼音 vuc 键序」+ 特殊键令牌（纯 ASCII）。
 *
 * 实测结论（2026-12-13，用户真机）：
 *   · 微软拼音的 `vuc<hex> ` **只对中文/非 ASCII 字符有效**，能正确上屏；
 *   · 对 ASCII（字母/数字/半角符号）**不转换**，会原样敲出来；
 *   · 因此不能把 ASCII 也编成 vuc（会原样输出 vucXXXX）。
 *
 * 所以本编码器：
 *   · 非 ASCII（BMP）→ `vuc` + 4 位十六进制 + 空格（输入法上屏该字）
 *   · ASCII 可打印（0x20–0x7E）→ 原样（VUC 文本里应尽量不带 ASCII；
 *     带的话在中文输入法下可能被处理成全角/拼音，属 IME 限制）
 *   · 换行 `\n` → `\u0003`（固件发 Enter）
 *   · 特殊键令牌 `{Ctrl+A}` 等 → `\u0004` + 名字 + `\u0002`（与 DirectTypist/GBK/UNICODE 一致；
 *     固件 keyseq_send_direct 的 0x04 分支负责解析成 HID 组合键，与编码方式无关）
 *   · BMP 外（emoji/𠮷）→ 跳过，避免整段失败
 *
 * 🔴 因此 VUC 模式适合**全中文/全角内容**；要打英文/数字/半角符号请用 GBK 或 UNICODE。
 */
object VucEncoder {

    private const val NEWLINE = '\u0003'
    /** 特殊键/组合键：`\u0004` + 名字 + `\u0002`，与固件 keyseq_send_direct 一致。 */
    private const val SPECIAL = '\u0004'
    private const val ALT_END = '\u0002'

    fun encode(text: String, maxLen: Int = 8192): String? {
        if (text.isEmpty()) return ""
        val sb = StringBuilder(text.length * 2)
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            /* 先看是不是 {特殊键} 令牌：与 DirectTypist 同一套名字规则，
             * 命中则发 0x04 指令，让组合键在 VUC 下也能用。 */
            if (ch == '{') {
                val close = text.indexOf('}', i + 1)
                if (close in (i + 2) until (i + 26)) {
                    val name = text.substring(i + 1, close)
                    if (DirectTypist.isSpecialToken(name)) {
                        sb.append(SPECIAL).append(name).append(ALT_END)
                        if (sb.length > maxLen) return null
                        i = close + 1
                        continue
                    }
                }
            }
            val cp = text.codePointAt(i)
            val cc = Character.charCount(cp)
            when {
                cp == '\n'.code -> sb.append(NEWLINE)
                cp == '\r'.code -> { /* 丢弃单独 CR */ }
                cp in 0x20..0x7E -> sb.append(cp.toChar())          // ASCII 原样
                cp <= 0xFFFF -> sb.append("vuc").append(hex4(cp)).append(' ')
                else -> { /* BMP 外：vuc 不支持，跳过 */ }
            }
            i += cc
            if (sb.length > maxLen) return null
        }
        return sb.toString()
    }

    /** 码点 → 4 位小写十六进制。 */
    private fun hex4(cp: Int): String {
        val h = Integer.toHexString(cp)
        return when (h.length) {
            1 -> "000$h"
            2 -> "00$h"
            3 -> "0$h"
            else -> h
        }
    }
}
