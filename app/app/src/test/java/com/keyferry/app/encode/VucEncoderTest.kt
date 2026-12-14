package com.keyferry.app.encode

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * VucEncoder 单测：非 ASCII 走 vuc 码点；ASCII 原样；换行回车；BMP 外跳过。
 */
class VucEncoderTest {

    @Test
    fun `中文转 vuc`() {
        assertEquals("vuc4e2d ", VucEncoder.encode("中"))
    }

    @Test
    fun `ASCII 原样保留`() {
        assertEquals("abc123", VucEncoder.encode("abc123"))
    }

    @Test
    fun `中英混排`() {
        assertEquals("vuc4e2d A", VucEncoder.encode("中A"))
    }

    @Test
    fun `换行转 0x03`() {
        assertEquals("vuc4e2d \u0003vuc6587 ", VucEncoder.encode("中\n文"))
    }

    @Test
    fun `全角字符走 vuc`() {
        // 全角 Ａ = U+FF21
        assertEquals("vucff21 ", VucEncoder.encode("Ａ"))
    }

    @Test
    fun `BMP外字符跳过而不整段失败`() {
        assertEquals("vuc4e2d vuc6587 ", VucEncoder.encode("中😀文"))
    }

    @Test
    fun `输出纯 ASCII`() {
        val out = VucEncoder.encode("汉字ＡＢ１，。")!!
        assertTrue("vuc 指令流必须纯 ASCII", out.all { it.code < 0x80 })
    }

    @Test
    fun `空串返回空`() {
        assertEquals("", VucEncoder.encode(""))
    }

    @Test
    fun `特殊键令牌转 0x04 指令`() {
        assertEquals("\u0004Ctrl+A\u0002", VucEncoder.encode("{Ctrl+A}"))
    }

    @Test
    fun `中文夹特殊键`() {
        assertEquals("vuc4e2d \u0004Enter\u0002", VucEncoder.encode("中{Enter}"))
    }

    @Test
    fun `非法令牌当普通 ASCII`() {
        assertEquals("{AB}", VucEncoder.encode("{AB}"))
    }

    @Test
    fun `特殊键后换行`() {
        assertEquals("\u0004Enter\u0002\u0003", VucEncoder.encode("{Enter}\n"))
    }
}
