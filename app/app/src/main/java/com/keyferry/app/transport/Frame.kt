package com.keyferry.app.transport

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 内容帧，逐字取自 docs/协议规范.md §1：小端序，7 字节固定头 + 载荷。
 * BLE TEXT 特征与 HTTP POST /api/text 共用同一个字节格式。
 */
object Frame {
    const val HEADER_SIZE = 7
    const val MODE_A = 0x01   // 原始 UTF-8
    const val MODE_B = 0x02   // 已编码的 vuc ASCII 键序
    const val MAX_LEN_DEFAULT = 8192
    const val MAX_U16 = 0xFFFF

    /**
     * mode 字节的 bit7 = 分片标志（与固件 protocol.h 的
     * KF_FRAME_MODE_CHUNK_MORE 一致）。
     *
     * 🔴 为什么需要：BLE 单次 ATT 写入上限 = MTU-3。MTU 517 时一次最多
     * 写 514 字节，减 7 字节帧头 = 507 字节正文。真机实测 payload=507
     * 接受、508 立刻回 GATT 错误 0x0D。而契约上限 4096，单帧送不进来。
     */
    const val MODE_CHUNK_MORE = 0x80

    /** BLE 单帧最大正文字节数（MTU 517 - 3 - 7）。 */
    const val BLE_MAX_CHUNK_PAYLOAD = 507

    /** 按契约校验：长度、模式、seq 都在这里挡住，调用方不必各自兜。 */
    fun build(seq: Long, mode: Int, payload: ByteArray, maxLen: Int = MAX_LEN_DEFAULT): ByteArray {
        require(seq in 1..0xFFFFFFFFL) { "seq 超出 u32 范围" }
        require(mode == MODE_A || mode == MODE_B) { "未知模式 $mode" }
        require(payload.isNotEmpty()) { "载荷为空" }
        require(payload.size <= maxLen) { "载荷 ${payload.size} 超过上限 $maxLen" }
        require(payload.size <= MAX_U16) { "载荷超过 u16 上限" }

        val buf = ByteBuffer.allocate(HEADER_SIZE + payload.size).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(seq.toInt())
        buf.putShort(payload.size.toShort())
        buf.put(mode.toByte())
        buf.put(payload)
        return buf.array()
    }

    /**
     * 构造分片帧（2026-12-10 新增）。
     *
     * 与单帧 build 的区别：`len` 字段填**整段内容的总长度**，而不是本片长度；
     * 每片的 payload 是内容的一段。固件按 len 累积，凑齐后拼成一帧。
     *
     * @param totalLen 整段内容的字节数（所有分片加起来）
     * @param more     true = 后面还有分片；false = 这是最后一片
     */
    fun buildChunk(
        seq: Long,
        mode: Int,
        totalLen: Int,
        chunk: ByteArray,
        more: Boolean,
    ): ByteArray {
        require(seq in 1..0xFFFFFFFFL) { "seq 超出 u32 范围" }
        require(mode == MODE_A || mode == MODE_B) { "未知模式 $mode" }
        require(chunk.isNotEmpty()) { "分片为空" }
        require(totalLen in 1..MAX_U16) { "总长度 $totalLen 超出 u16 范围" }
        require(chunk.size <= BLE_MAX_CHUNK_PAYLOAD) {
            "分片 ${chunk.size} 超过单帧上限 $BLE_MAX_CHUNK_PAYLOAD"
        }

        val buf = ByteBuffer.allocate(HEADER_SIZE + chunk.size).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(seq.toInt())
        buf.putShort(totalLen.toShort())
        buf.put((if (more) mode or MODE_CHUNK_MORE else mode).toByte())
        buf.put(chunk)
        return buf.array()
    }

    /**
     * 把内容切成不超过 [chunkSize] 的分片（2026-12-10 新增）。
     *
     * 🔴 不能简单按字节切：UTF-8 的中文一个字符占 3 字节，
     * 从中间切开会产生非法序列，固件的 UTF-8 校验会直接拒绝整段。
     * 这里按 UTF-8 字符边界切：若切点落在多字节字符中间，往前退到边界。
     */
    fun splitUtf8(payload: ByteArray, chunkSize: Int): List<ByteArray> {
        if (payload.size <= chunkSize) return listOf(payload)
        val out = ArrayList<ByteArray>((payload.size / chunkSize) + 1)
        var start = 0
        while (start < payload.size) {
            var end = minOf(start + chunkSize, payload.size)
            if (end < payload.size) {
                // 回退到 UTF-8 字符边界：连续字节 0b10xxxxxx 属于同一字符的续字节
                var back = 0
                while (end - back > start && back < 3 &&
                    (payload[end - back].toInt() and 0xC0) == 0x80
                ) {
                    back++
                }
                // 退到首字节后再退一格，让整个字符落到下一片
                if (back > 0) end -= (back + 1).coerceAtMost(end - start)
            }
            if (end <= start) end = minOf(start + chunkSize, payload.size)  // 兜底，绝不空转
            out.add(payload.copyOfRange(start, end))
            start = end
        }
        return out
    }

    fun parse(bytes: ByteArray): Parsed? {
        if (bytes.size < HEADER_SIZE) return null
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val seq = buf.int.toLong() and 0xFFFFFFFFL
        val len = buf.short.toInt() and 0xFFFF
        val modeRaw = buf.get().toInt() and 0xFF
        val mode = modeRaw and MODE_CHUNK_MORE.inv()
        if (mode != MODE_A && mode != MODE_B) return null
        // 分片帧的 len 是总长度，不等于本片长度，跳过这项校验
        if ((modeRaw and MODE_CHUNK_MORE) == 0 && len != bytes.size - HEADER_SIZE) return null
        return Parsed(seq, len, mode, bytes.copyOfRange(HEADER_SIZE, bytes.size))
    }

    data class Parsed(val seq: Long, val len: Int, val mode: Int, val payload: ByteArray)
}
