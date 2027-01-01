package com.keyferry.app.transport

/**
 * 两条链路共用的接口。上层 UI、剪贴板读取、错误提示完全共用，只换底层实现。
 * 链路单选互斥：切换时先断开上一个（协议规范 §0.4 / 开发文档 §5.1）。
 */
interface Transport {
    val kind: Kind

    suspend fun connect(): Result<Unit>
    suspend fun disconnect()

    /** 发送一帧内容，返回 STATUS JSON 原文 */
    suspend fun sendText(bytes: ByteArray, seq: Long, mode: Int): Result<String>
    suspend fun getStatus(): Result<String>
    suspend fun getLogSince(ts: Long): Result<String>
    suspend fun setConfig(key: String, value: String): Result<Unit>
    suspend fun sendCommand(json: String): Result<String>

    suspend fun go(): Result<Unit> = sendCommand("""{"c":"go"}""").map { }

    enum class Kind { BLE }

    /**
     * 连接可用性三态（2026-12-12 新增）。
     * 🔴 「连上了」不等于「能用」：设备设了访问密钥时，未认证的连接照样建立，
     *    但所有写操作会被固件拒绝（GATT 0x0E / 0x05）。UI 必须区分这两件事，
     *    否则会出现「显示已连接 · 待发送，一发就失败」。
     */
    enum class LinkState {
        /** 没连上。 */
        DISCONNECTED,
        /** 连上了，但设备已上锁且本次未认证 —— 只能用来看状态，不能发送。 */
        LOCKED,
        /** 连上且可用（未上锁，或已认证）。 */
        READY,
    }
}
