package com.keyferry.app.encode

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * DirectTypist 编码器单测。
 *
 * 指令流格式必须与固件 keyseq.c 的 keyseq_send_direct 严格一致：
 *   可打印 ASCII 原样；非 ASCII → \u0001 + 十进制 + \u0002；换行 → \u0003
 */
class DirectTypistTest {

    @Test
    fun `ASCII 原样保留`() {
        val out = DirectTypist.encode("Hello 123!", AltEncoding.GBK)!!
        assertEquals("Hello 123!", out)
    }

    @Test
    fun `GBK 模式中文转十进制码`() {
        // 「我」的 GBK = CE D2 = 0xCED2 = 52946
        val out = DirectTypist.encode("我", AltEncoding.GBK)!!
        assertEquals("\u000152946\u0002", out)
    }

    @Test
    fun `GBK 模式中英混排`() {
        val out = DirectTypist.encode("A我B", AltEncoding.GBK)!!
        assertEquals("A\u000152946\u0002B", out)
    }

    @Test
    fun `Unicode 模式用码点`() {
        // 「我」U+6211 = 25105
        val out = DirectTypist.encode("我", AltEncoding.UCS)!!
        assertEquals("\u000125105\u0002", out)
    }

    @Test
    fun `换行转成 0x03`() {
        val out = DirectTypist.encode("A\nB", AltEncoding.GBK)!!
        assertEquals("A\u0003B", out)
    }

    @Test
    fun `CRLF 只保留一个换行`() {
        val out = DirectTypist.encode("A\r\nB", AltEncoding.UCS)!!
        assertEquals("A\u0003B", out)
    }

    @Test
    fun `超长返回 null`() {
        val big = "中".repeat(3000)   // GBK 每字 2 字节 + 定界符，必然超 4096
        assertNull(DirectTypist.encode(big, AltEncoding.GBK, maxLen = 4096))
    }

    @Test
    fun `空串返回空`() {
        assertEquals("", DirectTypist.encode("", AltEncoding.GBK))
    }

    @Test
    fun `指令流里不含原始中文`() {
        val out = DirectTypist.encode("中文测试", AltEncoding.GBK)!!
        assertTrue("指令流必须是纯 ASCII", out.all { it.code < 0x80 })
    }

    @Test
    fun `按键估算 Alt 码约 6 次`() {
        // 一个中文 = Alt + 5 位数字 ≈ 6 次按键
        val out = DirectTypist.encode("我", AltEncoding.GBK)!!
        assertEquals(6, DirectTypist.estimateKeystrokes(out))
    }

    @Test
    fun `按键估算 ASCII 一次一个`() {
        val out = DirectTypist.encode("abc", AltEncoding.GBK)!!
        assertEquals(3, DirectTypist.estimateKeystrokes(out))
    }
}
