package com.keyferry.app

import com.keyferry.app.transport.Frame
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** v0.9.3 补齐 Frame.build 的契约边界校验（真机审查 P3）。 */
class FrameBoundaryTest {

    @Test
    fun `seq 上限 u32 可通过且解析正确`() {
        val bytes = Frame.build(0xFFFFFFFFL, Frame.MODE_A, "x".toByteArray())
        val p = Frame.parse(bytes)
        assertNotNull(p)
        assertTrue(p!!.seq == 0xFFFFFFFFL)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `seq 超过 u32 被拒`() {
        Frame.build(0x1_0000_0000L, Frame.MODE_A, "x".toByteArray())
    }

    @Test(expected = IllegalArgumentException::class)
    fun `未知模式被拒`() {
        Frame.build(1, 0x99, "x".toByteArray())
    }

    @Test(expected = IllegalArgumentException::class)
    fun `空载荷被拒`() {
        Frame.build(1, Frame.MODE_A, ByteArray(0))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `超过 maxLen 被拒`() {
        Frame.build(1, Frame.MODE_A, ByteArray(100), maxLen = 50)
    }

    @Test
    fun `解析拒绝非法模式`() {
        val bytes = Frame.build(1, Frame.MODE_A, "x".toByteArray())
        bytes[6] = 0x77
        assertNull(Frame.parse(bytes))
    }
}
