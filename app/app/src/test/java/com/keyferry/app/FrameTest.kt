package com.keyferry.app

import com.keyferry.app.transport.Frame
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FrameTest {

    @Test
    fun `小端 7 字节头往返`() {
        val payload = "hello".toByteArray()
        val bytes = Frame.build(0x01020304L, Frame.MODE_A, payload)
        assertEquals(Frame.HEADER_SIZE + payload.size, bytes.size)
        assertEquals(0x04.toByte(), bytes[0])       // seq 最低字节
        assertEquals(0x03.toByte(), bytes[1])
        assertEquals(5.toByte(), bytes[4])          // len 低字节
        assertEquals(0.toByte(), bytes[5])
        assertEquals(Frame.MODE_A.toByte(), bytes[6])

        val p = Frame.parse(bytes)!!
        assertEquals(0x01020304L, p.seq)
        assertEquals(5, p.len)
        assertEquals(Frame.MODE_A, p.mode)
        assertArrayEquals(payload, p.payload)
    }

    @Test
    fun `长度不符返回 null`() {
        val bytes = Frame.build(1, Frame.MODE_B, "vuc4e2d ".toByteArray())
        assertNull(Frame.parse(bytes.copyOf(bytes.size + 1)))
    }

    @Test
    fun `短于帧头返回 null`() {
        assertNull(Frame.parse(ByteArray(3)))
    }
}
