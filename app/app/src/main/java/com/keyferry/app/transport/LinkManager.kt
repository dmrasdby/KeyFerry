package com.keyferry.app.transport

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 链路管理：只有 BLE 一条。
 */
class LinkManager(private val ble: Transport) {

    private val mutex = Mutex()

    @Volatile
    private var active: Transport? = null

    /**
     * 统一「重新连接」：一次点击覆盖已配对直连与扫描新设备两种场景。
     *
     * 策略：先用已配对设备直连（快）；失败再自动降级为强制 BLE 扫描（慢但能找到新设备）。
     * 用户不用判断该点哪个，一次点击覆盖两种场景。
     */
    suspend fun reconnect(): Result<Unit> = mutex.withLock {
        runCatching { active?.disconnect() }
        active = null
        val bt = ble as? BleTransport

        // 第一步：已配对直连（forceScan=false）
        bt?.forceScan = false
        var r = ble.connect()
        if (r.isSuccess) { active = ble; return@withLock r }

        // 第二步：已配对失败 → 强制重新扫描
        bt?.forceScan = true
        try {
            r = ble.connect()
        } finally {
            bt?.forceScan = false
        }
        if (r.isSuccess) active = ble
        r
    }

    suspend fun ensureConnected(): Transport = mutex.withLock {
        val existing = active
        // 🔴 必须校验「真的还连着」：只判 active 非空会在连过一次后一直返回旧对象，
        //    断线/被锁后仍显示已连接。物理断开就丢弃重连。
        if (existing != null && (existing as? BleTransport)?.isConnectedNow() != false) {
            return@withLock existing
        }
        // 🔴 物理还连着（例如设备已上锁、处于 LOCKED）就不要重连：
        //    重连会被「已锁 + 无密钥」拦下，表现为「填了密钥仍提示未连接」。
        val bt = ble as? BleTransport
        if (bt?.isConnectedNow() == true) {
            active = ble
            return@withLock ble
        }
        if (existing != null) active = null
        val r = ble.connect()
        if (r.isFailure) throw IllegalStateException("链路未连接", r.exceptionOrNull())
        active = ble
        ble
    }

    suspend fun stop() = mutex.withLock {
        runCatching { active?.disconnect() }
        active = null
    }
}
