package com.keyferry.app.transport

import android.Manifest
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import androidx.annotation.RequiresPermission
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
/**
 * BLE 链路：原生 BluetoothGatt，不引第三方库。
 * UUID 逐字取自协议规范 §2（服务 0000，特征 0001~0008）。
 *
 * v0.9.3 修复（真机审查 P0）：
 * - connect 改 suspendCancellableCoroutine，回调不来也能被超时取消并关 GATT
 * - 写入等 onCharacteristicWrite 回调才判成功，不再 writeCharacteristic 返回 true 就算成功
 * - STATUS Notify 解析成结构体，供「确认 READY(seq)」使用
 * - 所有 GATT 状态放 @Volatile / 并发容器，回调线程与 IO 协程不再竞态
 * 🔴 任何日志调用都不传正文、热点密码或 token。
 */
class BleTransport(private val context: Context) : Transport {

    override val kind = Transport.Kind.BLE

    @Volatile private var gatt: BluetoothGatt? = null
    private val chars = ConcurrentHashMap<Int, BluetoothGattCharacteristic>()
    private val pendingWrites = ConcurrentHashMap<Int, CompletableDeferred<Result<Unit>>>()
    /** 主动读 STATUS 时等待 onCharacteristicRead 回调。 */
    @Volatile private var pendingRead: CompletableDeferred<Unit>? = null
    // 🔴 全局写锁：Android 同一时刻只允许一个 GATT 操作。原来只按 mid 串行，
    // 后台 setConfig（如自动设 usb_msc/key_delay，mid 0x0005）和发送（0x0001）
    // 会撞车 → 第二个 writeCharacteristic 同步返回 false →「写入启动失败」。
    // 用一把全局锁把所有特征写入串起来。
    private val writeLock = Mutex()
    /** 串行化 STATUS 主动读：AppNav 循环与 HomeScreen 轮询会并发调 readStatusOnce，
     *  同一 GATT 并发 readCharacteristic 会互相抢、报错。 */
    private val statusReadLock = Mutex()

    @Volatile private var statusJson: String = ""
    @Volatile private var connectionReady = false
    /** 协商后的 ATT MTU。默认 23（BLE 最小），onMtuChanged 后更新。 */
    @Volatile private var mtuSize = 23
    /** App 级访问密钥；非空时每次连接成功后自动 auth。由 AppContainer 从设置同步。 */
    @Volatile var ctrlKey: String = ""
    /**
     * 连接时用它同步读取持久化密钥。
     * 🔴 修「每次重启都要重新输密钥」：原来只靠 AppContainer 里异步 collect 灌 ctrlKey，
     *    自动连接往往先跑，此刻内存里还是空串 → 误判 LOCKED。连接时直接读一次即可消除竞态。
     */
    @Volatile var keyReader: (suspend () -> String)? = null
    /** 为 true 时 ensureBonded 跳过「已配对直接用」，强制重新扫描（「扫描新设备」按钮用）。 */
    @Volatile var forceScan: Boolean = false
    /** 连接可用性三态。由连接流程与 STATUS 的 locked/authed 共同决定。 */
    @Volatile var linkState: Transport.LinkState = Transport.LinkState.DISCONNECTED
        private set
    /** 本次连接是否已通过密钥认证（设备未上锁时恒为 true）。 */
    @Volatile var authedNow: Boolean = false
        private set
    /**
     * 🔴 本连接是否真正发过 auth 并成功。设备端 s_authed 是**连接级**的，
     *    每次新连接都会被重置为「未上锁才 true」；App 若不按连接跟踪，
     *    重连后就会「显示已认证、一发却被拒（GATT 0x0E）」。
     */
    @Volatile private var authedThisConn: Boolean = false
    /** 最近一次认证成功的密钥，重连后补认证用。 */
    @Volatile private var lastGoodKey: String = ""
    /** 最近一次连接失败/被锁的原因，供 UI 提示（空 = 无）。 */
    @Volatile var lastIssue: String = ""
        private set

    /**
     * 用给定密钥认证（setkey 成功后立即调用，避免「填了密钥还要再连一次」）。
     * 成功后 linkState 变 READY、authedNow=true。
     */
    suspend fun authWith(key: String): Result<Unit> {
        if (key.isEmpty()) return Result.failure(IllegalStateException("密钥为空"))
        val r = runCatching {
            writeChar(0x0003, JSONObject().put("c", "auth").put("k", key).toString().toByteArray())
                .getOrThrow()
        }
        return if (r.isSuccess) {
            authedNow = true
            authedThisConn = true
            lastGoodKey = key
            linkState = Transport.LinkState.READY
            lastIssue = ""
            Result.success(Unit)
        } else {
            authedNow = false
            linkState = Transport.LinkState.LOCKED
            lastIssue = "密钥不正确"
            Result.failure(IllegalStateException("密钥不正确"))
        }
    }

    /** 重新读一次设备状态并刷新 linkState（供 UI 轮询用）。 */
    suspend fun refreshState() {
        if (!isConnectedNow()) {
            // 物理已断：连 gatt 一起清掉，避免 isConnectedNow 永远为 true
            markDisconnected(gatt)
            linkState = Transport.LinkState.DISCONNECTED
            return
        }
        readStatusOnce()
        val st = currentStatus()
        if (!st.locked) {
            authedNow = true
            linkState = Transport.LinkState.READY
        } else if (st.authed) {
            // 设备 STATUS 明确说本连接已认证 → READY（不再依赖可能没被置位的本地标志）
            authedNow = true
            linkState = Transport.LinkState.READY
            if (lastIssue.isNotEmpty()) lastIssue = ""
        } else {
            authedNow = false
            linkState = Transport.LinkState.LOCKED
        }
    }

    private fun uuid(mid: Int) = UUID.fromString("4B464552-%04X-1000-8000-00805F9B34FB".format(mid))

    private fun parseStatus(json: String): DeviceStatus = try {
        val o = JSONObject(json)
        DeviceStatus(
            usb = o.optString("usb", "detached"),
            ready = o.optLong("ready", 0L),
            link = o.optString("link", "ble"),
            mode = o.optString("mode", "A"),
            profile = o.optString("profile", "P2"),
            err = o.optInt("err", 0),
            rssi = o.optInt("rssi", 0),
            fw = o.optString("fw", ""),
            busy = o.optBoolean("busy", false),
            ip = o.optString("ip", "0.0.0.0"),
            locked = o.optBoolean("locked", false),
            authed = o.optBoolean("authed", false),
        )
    } catch (e: Exception) {
        DeviceStatus()
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    override suspend fun connect(): Result<Unit> {
        // 重复连接先关旧的，避免 GATT 泄漏
        runCatching { gatt?.close() }
        gatt = null
        chars.clear()
        connectionReady = false

        // 🔴 先确保已配对：没有配对就现场扫描 + createBond。
        // 原实现直接要求 bondedDevices 里已有设备，否则报「未找到已配对的 KeyFerry 设备」，
        // 用户完全不知道该去哪配对 —— 这就是「没有明确流程」的根因。
        val device = ensureBonded().getOrElse { return Result.failure(it) }

        val rr = withTimeoutOrNull(CONNECT_TIMEOUT_MS) {
            suspendCancellableCoroutine { cont ->
                val resumed = AtomicBoolean(false)
                fun finish(r: Result<Unit>) {
                    if (resumed.compareAndSet(false, true) && cont.isActive) cont.resume(r)
                }

                val callback = object : BluetoothGattCallback() {
                    // 🔴 服务发现只做一次。原实现把 discoverServices() 挂在
                    // onMtuChanged 的成功分支里 —— 一旦 MTU 协商失败、或某些
                    // 机型/系统版本根本不回调 onMtuChanged，连接流程就永远卡住：
                    // 表现为「连上了（status=0）、MTU 也打印了 517，但从不发现服务、
                    // 发不出数据」。真机 2026-12-08 在 MIUI 上踩到。
                    val discovered = AtomicBoolean(false)
                    fun discoverOnce(g: BluetoothGatt) {
                        if (discovered.compareAndSet(false, true)) g.discoverServices()
                    }

                    override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
                        val failed = status != BluetoothGatt.GATT_SUCCESS
                        val disconnected = newState == BluetoothProfile.STATE_DISCONNECTED
                        if (failed || disconnected) {
                            // 🔴 关键修复（2026-12-12）：连接**建立之后**设备关机 / 蓝牙关闭 /
                            //    超出范围时也会走这里，但此时连接协程早已结束，finish() 是空操作。
                            //    原来只调 finish()，connectionReady 永远停在 true，
                            //    表现为「设备已关，App 仍显示已连接」。
                            markDisconnected(g)
                            finish(Result.failure(IllegalStateException(
                                if (failed) "连接失败 status=$status" else "连接已断开")))
                            return
                        }
                        if (newState == BluetoothProfile.STATE_CONNECTED) g.requestMtu(517)
                    }

                    override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
                        // 🔴 必须记住协商结果：writeChar 用它判断单次写入上限。
                        // 不记的话会一直按默认 23 算，或者按硬编码 517 算，
                        // 导致超长写入被 Android 静默截断（真机踩过）。
                        if (status == BluetoothGatt.GATT_SUCCESS && mtu > 0) {
                            mtuSize = mtu
                        }
                        // 成功与否都继续往下走：MTU 只影响吞吐，不该决定连接成败
                        discoverOnce(g)
                    }

                    override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
                        if (status != BluetoothGatt.GATT_SUCCESS) {
                            finish(Result.failure(IllegalStateException("服务发现失败")))
                            return
                        }
                        val svc = g.getService(uuid(0x0000))
                        if (svc == null) {
                            finish(Result.failure(IllegalStateException("KeyFerry 服务缺失")))
                            return
                        }
                        for (mid in 0x0001..0x0008) {
                            svc.getCharacteristic(uuid(mid))?.let { chars[mid] = it }
                        }
                        chars[0x0004]?.let { g.setCharacteristicNotification(it, true) }
                        chars[0x0007]?.let { g.setCharacteristicNotification(it, true) }
                        if (!chars.containsKey(0x0001)) {
                            finish(Result.failure(IllegalStateException("TEXT 特征缺失")))
                            return
                        }
                        connectionReady = true
                        // 新连接：设备端 s_authed 已清零，本地标记同步清零
                        authedThisConn = false
                        finish(Result.success(Unit))
                    }

                    override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
                        if (c.uuid == uuid(0x0004)) {
                            @Suppress("DEPRECATION")
                            statusJson = c.getStringValue(0).orEmpty()
                        }
                    }

                    @Deprecated("Deprecated in API 33")
                    override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
                        if (c.uuid == uuid(0x0004) && status == BluetoothGatt.GATT_SUCCESS) {
                            @Suppress("DEPRECATION")
                            statusJson = c.getStringValue(0).orEmpty()
                        }
                        pendingRead?.complete(Unit)
                    }

                    override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
                        val mid = (0x0001..0x0008).firstOrNull { chars[it]?.uuid == c.uuid } ?: return
                        val deferred = pendingWrites.remove(mid) ?: return
                        deferred.complete(
                            if (status == BluetoothGatt.GATT_SUCCESS) Result.success(Unit)
                            else Result.failure(IllegalStateException(gattErrorText(status)))
                        )
                    }
                }

                val g = try {
                    device.connectGatt(context, false, callback)
                } catch (e: SecurityException) {
                    finish(Result.failure(e))
                    null
                }
                if (g != null) gatt = g else return@suspendCancellableCoroutine

                // 🔴 兜底：部分机型不回调 onMtuChanged（或 requestMtu 直接失败），
                // 那样 discoverServices 永远不会被调用。这里 1.5 秒后检查一次，
                // 还没开始发现服务就主动发起，保证连接流程一定往下走。
                Thread {
                    try {
                        Thread.sleep(1500)
                        if (resumed.get()) return@Thread
                        callback.discoverOnce(g)
                    } catch (_: Exception) {
                    }
                }.start()

                // 关键：取消时关闭 GATT，避免 withTimeout 之后仍挂住
                cont.invokeOnCancellation {
                    runCatching { g.close() }
                    gatt = null
                    connectionReady = false
                    pendingWrites.values.forEach { it.complete(Result.failure(IllegalStateException("连接已取消"))) }
                    pendingWrites.clear()
                }
            }
        } ?: Result.failure(IllegalStateException("连接超时"))
        // 连上后先读 STATUS 判断设备是否上锁：
        //   · 设备已锁 + 本地无密钥 → 直接失败（否则「显示已连接但一发就失败」）
        //   · 本地有密钥 → 先 auth；不对则失败
        if (rr.isSuccess) {
            // 🔴 先主动读 STATUS，确保 locked 是真实值（否则默认 false 会误判成未上锁）
            readStatusOnce()
            val st = currentStatus()
            // 🔴 连接时同步读最新密钥（消除启动时 collect 尚未灌值的竞态）
            if (ctrlKey.isEmpty()) {
                runCatching { keyReader?.invoke() }.getOrNull()?.let { if (it.isNotEmpty()) ctrlKey = it }
            }
            val k = ctrlKey
            if (st.locked && k.isEmpty()) {
                // 🔴 不关闭连接：保持「已连接但被锁」状态，UI 才能提示并给跳转按钮。
                authedNow = false
                linkState = Transport.LinkState.LOCKED
                lastIssue = "设备已设置访问密钥，请填入密钥"
                // 🔴 连接真实建立（gatt 在），只是被锁。返回 success 让 LinkManager 记 active，
                //    否则 ensureConnected 每 3 秒反复重连，干扰密钥输入与认证。
                return Result.success(Unit)
            }
            if (k.isNotEmpty()) {
                val ar = writeChar(0x0003, JSONObject().put("c", "auth").put("k", k).toString().toByteArray())
                if (ar.isFailure) {
                    authedNow = false
                    linkState = Transport.LinkState.LOCKED
                    lastIssue = "访问密钥不正确"
                    // 密钥不对也保留连接，便于改密钥重试；不建新 gatt
                    return Result.success(Unit)
                }
                // 🔴 认证成功：必须把状态置 READY，否则 refreshState 用 authedNow=false 会把
                //    「已认证」误判成 LOCKED → 每次都提示需密钥（本次核心 bug）。
                authedNow = true
                authedThisConn = true
                lastGoodKey = k
                linkState = Transport.LinkState.READY
                lastIssue = ""
            } else if (!st.locked) {
                // 设备未上锁：本连接天然可用，标记 authedThisConn 避免每次发送都去读 STATUS
                authedNow = true
                authedThisConn = true
                linkState = Transport.LinkState.READY
                lastIssue = ""
            }
        }
        return rr
    }

    /**
     * 确保设备已配对：已配对直接用；没配对就扫描 + createBond。
     *
     * 流程（对应文档「蓝牙配对流程」）：
     *   1. bondedDevices 里已有 KeyFerry → 直接返回（绝大多数情况）
     *   2. 没有 → BLE 扫描，按名字找 KeyFerry（10 秒超时）
     *   3. 找到 → createBond() 发起配对，等 BOND_STATE_CHANGED 到 BOND_BONDED
     *   4. 配对失败 → 给出可操作提示（去系统蓝牙设置手动配对）
     *
     * 🔴 固件侧是 Just Works（无屏无输入），配对时系统会弹一个确认框，用户点确定即可。
     */
    @RequiresPermission(allOf = [Manifest.permission.BLUETOOTH_SCAN,
                                 Manifest.permission.BLUETOOTH_CONNECT])
    suspend fun ensureBonded(
        scanTimeoutMs: Long = 10_000,
        bondTimeoutMs: Long = 30_000,
    ): Result<BluetoothDevice> {
        val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        val adapter = manager.adapter
            ?: return Result.failure(IllegalStateException("本机没有蓝牙适配器"))
        if (!adapter.isEnabled) {
            return Result.failure(IllegalStateException("蓝牙未开启，请先打开蓝牙"))
        }

        // 1. 已配对直接返回（forceScan 时跳过，强制重新扫描找设备）
        if (!forceScan) {
            adapter.bondedDevices?.firstOrNull { it.name?.startsWith("KeyFerry") == true }
                ?.let { return Result.success(it) }
        }

        // 2. 扫描
        val scanner = adapter.bluetoothLeScanner
            ?: return Result.failure(IllegalStateException("蓝牙扫描不可用"))
        val found = CompletableDeferred<BluetoothDevice>()
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val d = result.device
                @Suppress("DEPRECATION")
                val n = d.name ?: result.scanRecord?.deviceName
                if (n?.startsWith("KeyFerry") == true && !found.isCompleted) {
                    found.complete(d)
                }
            }
            override fun onScanFailed(errorCode: Int) {
                if (!found.isCompleted) {
                    found.completeExceptionally(
                        IllegalStateException("扫描失败 errorCode=$errorCode"))
                }
            }
        }
        val device = try {
            scanner.startScan(cb)
            withTimeout(scanTimeoutMs) { found.await() }
        } catch (e: Exception) {
            return Result.failure(IllegalStateException(
                "10 秒内没扫到 KeyFerry。请确认：设备已上电、没被别的手机连着。", e))
        } finally {
            runCatching { scanner.stopScan(cb) }
        }

        // 3. 发起配对
        // 🔴 用 Channel 而不是 CompletableDeferred：配对过程会连续来多个
        // BOND_STATE_CHANGED（NONE→BONDING→BONDED），CompletableDeferred 只能完成一次，
        // 第二轮 complete() 会抛 IllegalStateException 把配对流程打断。
        val bondEvents = kotlinx.coroutines.channels.Channel<Int>(
            kotlinx.coroutines.channels.Channel.CONFLATED)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, intent: Intent?) {
                if (intent?.action != BluetoothDevice.ACTION_BOND_STATE_CHANGED) return
                val d = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                }
                if (d?.address != device.address) return
                val state = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE,
                                               BluetoothDevice.BOND_NONE)
                bondEvents.trySend(state)
            }
        }
        context.registerReceiver(receiver,
            IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED))
        try {
            // 已配对的设备 createBond 会返回 true 但不发广播，先查一次状态
            if (device.bondState == BluetoothDevice.BOND_BONDED) return Result.success(device)
            if (!device.createBond()) {
                return Result.failure(IllegalStateException(
                    "发起配对失败。请到「设置 → 蓝牙」手动配对 KeyFerry。"))
            }
            // 等 BOND_BONDED 或 BOND_NONE，中途的 BOND_BONDING 忽略
            withTimeout(bondTimeoutMs) {
                for (st in bondEvents) {
                    when (st) {
                        BluetoothDevice.BOND_BONDED -> return@withTimeout
                        BluetoothDevice.BOND_NONE ->
                            throw IllegalStateException("配对被拒绝或失败")
                    }
                }
            }
            return Result.success(device)
        } catch (e: IllegalStateException) {
            return Result.failure(IllegalStateException(
                "${e.message}。请到「设置 → 蓝牙」手动配对 KeyFerry 后重试。", e))
        } catch (e: Exception) {
            return Result.failure(IllegalStateException(
                "配对超时（30 秒）。请到「设置 → 蓝牙」手动配对 KeyFerry 后重试。", e))
        } finally {
            bondEvents.close()
            runCatching { context.unregisterReceiver(receiver) }
        }
    }

    /**
     * 统一处理「连接已断开」：清本地状态 + 通知 UI。
     * 设备关机 / 蓝牙关闭 / 走出范围都会走到这里。
     */
    private fun markDisconnected(g: BluetoothGatt?) {
        connectionReady = false
        authedThisConn = false
        authedNow = false
        linkState = Transport.LinkState.DISCONNECTED
        chars.clear()
        pendingWrites.values.forEach {
            it.complete(Result.failure(IllegalStateException("连接已断开")))
        }
        pendingWrites.clear()
        pendingRead?.complete(Unit)
        pendingRead = null
        runCatching { g?.close() }
        if (gatt === g) gatt = null
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    override suspend fun disconnect() {
        markDisconnected(gatt)
        gatt = null
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    /**
     * 发送内容帧（2026-12-10 改为自动分片）。
     *
     * 🔴 为什么必须分片：BLE 单次 ATT 写入上限 = MTU-3。MTU 517 时
     * 一次最多写 514 字节，减 7 字节帧头 = 507 字节正文。真机实测
     * payload=507 接受、508 立刻回 GATT 错误 0x0D。
     * 而契约上限 4096 —— 单帧根本送不进来，用户发长文本会静默失败。
     *
     * 分片协议见 Frame.buildChunk / splitUtf8：len 字段填总长度，
     * mode 的 bit7 标记「后面还有」。固件累积到总长度后拼成一帧校验。
     *
     * 短内容（≤507 字节）仍走单帧，省一次往返。
     */
    /**
     * 发送内容帧（2026-12-10 改为自动分片）。
     *
     * 🔴 参数 `bytes` 是**已经拼好 7 字节帧头的完整帧**（Transport 接口的
     *    既有契约，调用方 HomeScreen / ShareSender 都用 Frame.build 产出）。
     *    这里必须把帧头拆出来、只对 payload 分片 —— 早期版本误把它当成
     *    裸 payload 又套了一层 Frame.build，导致设备收到「帧头当正文」，
     *    表现为只敲出一个乱码字符。这是真机反馈「只会出现一个特殊符号」的根因。
     *
     * 🔴 为什么必须分片：BLE 单次 ATT 写入上限 = MTU-3。MTU 517 时
     * 一次最多写 514 字节，减 7 字节帧头 = 507 字节正文。真机实测
     * payload=507 接受、508 立刻回 GATT 错误 0x0D。
     *
     * 分片协议见 Frame.buildChunk / splitUtf8：len 字段填总长度，
     * mode 的 bit7 标记「后面还有」。固件累积到总长度后拼成一帧校验。
     */
    /**
     * 🔴 发送前保障：确保「本连接」已认证。
     * 设备 s_authed 是连接级的，重连后清零；这里按需补认证，避免
     * 「显示已认证、一发就报设备已上锁」。
     */
    private suspend fun ensureAuthedThisConn(): Result<Unit> {
        if (authedThisConn) return Result.success(Unit)
        // 🔴 必须主动读一次真实 STATUS：缓存可能是上一连接/旧值（locked=false），
        //    据此跳过认证会让设备拒收（GATT 0x0E）。
        readStatusOnce()
        val st = currentStatus()
        if (!st.locked) { authedThisConn = true; return Result.success(Unit) }
        val k = ctrlKey.ifEmpty { lastGoodKey }
        if (k.isEmpty()) return Result.failure(IllegalStateException("设备已上锁，需要访问密钥"))
        return if (authWith(k).isSuccess) Result.success(Unit)
        else Result.failure(IllegalStateException("设备已上锁，密钥无效或未认证"))
    }

    override suspend fun sendText(bytes: ByteArray, seq: Long, mode: Int): Result<String> {
        ensureAuthedThisConn().onFailure { return Result.failure(it) }
        // 短到连帧头都不够：原样发出，让设备按协议报错，语义最清晰
        if (bytes.size < Frame.HEADER_SIZE) {
            return writeChar(0x0001, bytes).map { statusJson }
        }
        // 拆出帧头里的真实 payload。🔴 用帧内声明的 mode 而不是入参 mode：
        // 调用方传的 mode 可能和帧里不一致（比如调试时手工改过帧），
        // 以帧内为准才是设备实际会校验的那个。
        val parsed = Frame.parse(bytes)
            ?: return Result.failure(IllegalStateException("帧格式非法（长度或模式不符）"))
        val payload = parsed.payload

        // 分片大小跟着**实际协商的 MTU** 走，不能写死 507：
        // 若协商结果只有 247，单次上限就变成 244-7=237，写死 507 会被
        // writeChar 的 MTU 保护直接拒掉，长文本永远发不出去。
        // 🔴 分片封顶 180 字节：帧 = payload+7。实测把分片撑到「正好 MTU-3」(514) 时
        //    Android 的 writeCharacteristic 会直接返回 false（写入启动失败），而小帧正常。
        //    保守 180 留足余量，规避边界问题；代价是片数多一点。
        val maxChunk = minOf(mtuSize - 3 - Frame.HEADER_SIZE, 180).coerceAtLeast(20)
        if (payload.size <= maxChunk) {
            // 单帧放得下：原样发出，省一次重组
            val r = writeChar(0x0001, bytes)
            if (r.isFailure) {
                return Result.failure(IllegalStateException(
                    explainReject(r.exceptionOrNull()?.message ?: "写入被拒")))
            }
            return r.map { statusJson }
        }

        val chunks = Frame.splitUtf8(payload, maxChunk)
        chunks.forEachIndexed { i, chunk ->
            val more = i < chunks.size - 1
            val fr = Frame.buildChunk(seq, parsed.mode, payload.size, chunk, more)
            // 🔴 分片要重试：真机实测偶发 GATT 错误 0x0E (Unlikely Error)，
            // 是 NimBLE 在连续写入时的瞬时拒绝，重发一次就好。
            // 不重试的话 8 片里坏一片就整段作废，用户看到「发了一半没反应」。
            var lastErr: Throwable? = null
            var sent = false
            for (attempt in 0 until 5) {
                val r = writeChar(0x0001, fr)
                if (r.isSuccess) { sent = true; break }
                lastErr = r.exceptionOrNull()
                kotlinx.coroutines.delay(60L * (attempt + 1))
            }
            if (!sent) {
                return Result.failure(
                    IllegalStateException(
                        "第 ${i + 1}/${chunks.size} 片失败(帧${fr.size}B/MTU${mtuSize})：${lastErr?.message}")
                )
            }
            // 分片之间让出时间，避免把 NimBLE 的写队列塞满
            if (more) kotlinx.coroutines.delay(25)
        }
        return Result.success(statusJson)
    }

    /** 等 STATUS Notify 里的 ready >= seq 才算真正落盘（契约 §1 第 6 步）。 */
    suspend fun awaitReady(seq: Long, timeoutMs: Long = READY_TIMEOUT_MS): Result<DeviceStatus> {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val s = parseStatus(statusJson)
            if (s.ready >= seq && s.err == 0) return Result.success(s)
            if (s.err != 0) return Result.failure(IllegalStateException("设备返回错误码 ${s.err}"))
            kotlinx.coroutines.delay(80)
        }
        return Result.failure(IllegalStateException("等待 READY 超时"))
    }

    fun currentStatus(): DeviceStatus = parseStatus(statusJson)

    /**
     * 主动读一次设备 STATUS 特征并刷新 statusJson。
     * 🔴 关键：STATUS 是 NOTIFY，连接刚建立时通知还没到，statusJson 为空 →
     *    currentStatus() 返回默认 DeviceStatus()（locked=false），会把「已上锁」
     *    误判成「未上锁」→ 状态卡错误显示「已连接·待发送」。所以判定前必须先读一次。
     */
    suspend fun readStatusOnce(timeoutMs: Long = 1_500L): Boolean = statusReadLock.withLock {
        val g = gatt ?: return@withLock false
        val ch = chars[0x0004] ?: return@withLock false
        val d = CompletableDeferred<Unit>()
        pendingRead = d
        val started = runCatching { g.readCharacteristic(ch) }.getOrDefault(false)
        if (!started) { pendingRead = null; return@withLock false }
        val done = withTimeoutOrNull(timeoutMs) { runCatching { d.await() }.isSuccess } ?: false
        pendingRead = null
        done
    }

    /** 当前 GATT 是否真的连着。自动重连逻辑用它做探活，比读 STATUS 可靠。 */
    fun isConnectedNow(): Boolean = connectionReady && gatt != null

    /**
     * 🔴 蓝牙适配器是否仍开启。
     * 用户关蓝牙 / 关设备时，Android **不一定**回调 onConnectionStateChange，
     * 所以必须主动查适配器状态，否则界面会一直停在「已连接」。
     */
    fun isAdapterEnabled(): Boolean = runCatching {
        val m = context.getSystemService(Context.BLUETOOTH_SERVICE) as? android.bluetooth.BluetoothManager
        m?.adapter?.isEnabled == true
    }.getOrDefault(false)

    override suspend fun getStatus(): Result<String> = Result.success(statusJson)
    override suspend fun getLogSince(ts: Long): Result<String> = Result.success("")
    override suspend fun setConfig(key: String, value: String): Result<Unit> {
        val json = JSONObject().put(key, value).toString()
        return writeChar(0x0005, json.toByteArray()).map { }
    }
    override suspend fun sendCommand(json: String): Result<String> {
        // auth/setkey/delkey 本身不受限，其余命令需本连接已认证
        val isAuthCmd = json.contains("\"auth\"") || json.contains("\"setkey\"") || json.contains("\"delkey\"")
        if (!isAuthCmd) ensureAuthedThisConn().onFailure { return Result.failure(it) }
        val r = writeChar(0x0003, json.toByteArray()).map { statusJson }
        // 🔴 固件在 setkey/delkey 成功后会把 s_authed 置 true（本连接已授权），
        //    这里同步本地标记，避免紧接着的发送又去做一次多余认证。
        if (r.isSuccess && (json.contains("\"setkey\"") || json.contains("\"delkey\""))) {
            authedThisConn = true
            authedNow = true
            linkState = Transport.LinkState.READY
        }
        return r
    }

    /** WIFI 特征只写不回读：凭据下发给设备写 NVS，App 不持久化明文密码。
     *  用 JSONObject 构造，密码含引号/换行也不会破坏 JSON。 */
    /**
     * 下发 WiFi 凭据。
     *
     * 🔴 [token] 是 2026-12-11 新增的可选参数，修「热点链路必然 401」。
     *
     * 背景：原来 token 由**设备**在配网时生成并写 NVS，而契约规定
     * 「token 绝不回读」——于是 App 手里永远是空串，所有 HTTP 请求被判 401，
     * 整条热点链路是死的。
     *
     * 现在反过来：App 生成 token 并随凭据一起下发。App 自己本来就知道，
     * 所以设备仍然不需要回读，红线不破。
     * 固件 handle_wifi 只在 token 格式合法（16-64 个 hex）时才采用，
     * 不传则退化为「设备自己生成」（旧行为，热点链路仍不可用）。
     */
    suspend fun provisionWifi(ssid: String, pass: String, token: String = ""): Result<Unit> {
        val obj = JSONObject().put("ssid", ssid).put("pass", pass)
        if (token.isNotEmpty()) obj.put("token", token)
        return writeChar(0x0006, obj.toString().toByteArray()).map { }
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    private suspend fun writeChar(mid: Int, data: ByteArray): Result<Unit> = writeLock.withLock {
        val c = chars[mid] ?: return@withLock Result.failure(IllegalStateException("特征 $mid 未就绪"))
        val g = gatt ?: return@withLock Result.failure(IllegalStateException("BLE 未连接"))

        // 🔴 单次 ATT 写入不能超过 MTU-3。真机 2026-12-08 实测：
        // 480 字节载荷（+7 帧头 = 487）成功，1000 字节被静默截断成 480 —— 
        // Android 的 writeCharacteristic 在超长时不报错，只写前面一段，
        // 设备收到的帧头 len 与实际字节数不符，整帧被丢弃。
        //
        // 协议 §1 要求一帧一次写入，所以这里不能简单切片（切片会破坏帧）。
        // 正确做法：超过 MTU 上限就直接拒绝，让上层给出明确错误，
        // 而不是"发出去一半、设备静默丢弃"这种最难排查的行为。
        val maxPayload = (mtuSize - 3).coerceAtLeast(20)
        if (data.size > maxPayload) {
            return@withLock Result.failure(IllegalStateException(
                "内容 ${data.size} 字节超过单次 BLE 写入上限 $maxPayload 字节" +
                    "（MTU $mtuSize）。请缩短内容。"))
        }

        val deferred = CompletableDeferred<Result<Unit>>()
        val prev = pendingWrites.putIfAbsent(mid, deferred)
        if (prev != null) return@withLock Result.failure(IllegalStateException("上一帧仍在写入"))

        @Suppress("DEPRECATION")
        c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        @Suppress("DEPRECATION")
        c.value = data
        @Suppress("DEPRECATION")
        val started = g.writeCharacteristic(c)
        if (!started) {
            pendingWrites.remove(mid)
            return@withLock Result.failure(IllegalStateException("写入启动失败"))
        }

        // 等 onCharacteristicWrite；超时后不再认为成功
        val r = withTimeoutOrNull(WRITE_TIMEOUT_MS) { deferred.await() }
        if (r == null) {
            pendingWrites.remove(mid)   // 🔴 超时必须清理，否则下一次报「上一帧仍在写入」
            Result.failure(IllegalStateException("写入确认超时"))
        } else {
            r
        }
    }

    /**
     * 把 GATT 写失败状态码翻译成人话。
     * 🔴 0x05 / 0x0E 这类基本都是「设备已上锁、本次连接未认证」，
     *    原来只显示「写入失败 status=14」，用户完全不知道该怎么办。
     */
    private fun gattErrorText(status: Int): String = when (status) {
        // 🔴 14/0x0E 是固件「业务层拒绝」的统一映射（kf_ble_on_write 返回非 0 即此码），
        //    原因可能是「未认证」也可能是「seq 不递增 / 帧格式错」，不能一概说成上锁。
        14 -> "设备拒绝了本次写入（可能是密钥未通过，或序号/帧格式不符）。请重连后重试"
        5, 15 -> "设备已上锁，需要访问密钥（设置 → 设备 → 访问控制）"
        2, 0x85 -> "设备未找到或已断开，请重连"
        3, 0x80 -> "设备未就绪，请稍后重试"
        8 -> "连接超时，请重连"
        else -> "写入失败（错误码 $status），请重连后重试"
    }

    /**
     * 写入被拒后，读一次 STATUS 给出**准确原因**。
     * 🔴 固件把业务错误（seq 不递增 / 帧格式错 / 未认证）统一映射成 GATT 0x0E，
     *    只看状态码无法区分；读 STATUS.err 才能告诉用户到底怎么了。
     */
    private suspend fun explainReject(fallback: String): String {
        readStatusOnce()
        val st = currentStatus()
        if (st.locked && !st.authed) return "设备已上锁，请先在 设置→设备→访问控制 填入密钥"
        return when (st.err) {
            11 -> "序号未递增（设备记着更大的序号）。已自动改用时间戳序号，请重试一次"
            12 -> "帧长度与声明不符，请重试"
            13 -> "内容编码错误，请检查内容"
            14 -> "内容超过长度上限"
            else -> fallback
        }
    }

    companion object {
        const val CONNECT_TIMEOUT_MS = 8_000L
        const val WRITE_TIMEOUT_MS = 3_000L
        const val READY_TIMEOUT_MS = 2_000L
    }
}

/** STATUS JSON 的解析结果，供 UI 显示真实状态，不再硬编码「主机活跃」。 */
data class DeviceStatus(
    val usb: String = "detached",
    val ready: Long = 0L,
    val link: String = "ble",
    val mode: String = "A",
    val profile: String = "P2",
    val err: Int = 0,
    val rssi: Int = 0,
    val fw: String = "",
    val busy: Boolean = false,
    val ip: String = "0.0.0.0",
    /** 设备是否设了访问密钥。 */
    val locked: Boolean = false,
    /** 本次连接是否已通过密钥认证。 */
    val authed: Boolean = false,
)
