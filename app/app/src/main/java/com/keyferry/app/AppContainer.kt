package com.keyferry.app

import kotlinx.coroutines.flow.first
import android.content.Context
import androidx.room.Room
import com.keyferry.app.data.KeyFerryDatabase
import com.keyferry.app.data.Settings
import com.keyferry.app.log.Logger
import com.keyferry.app.share.SeqRepository
import com.keyferry.app.transport.BleTransport
import com.keyferry.app.transport.LinkManager
import com.keyferry.app.transport.Transport
import kotlinx.coroutines.launch

/**
 * 手写依赖容器：把 data / log / transport 三层在应用生命周期里组合起来。
 *
 * 🔴 手机热点链路（含 Bearer token / HotspotTransport / 配网）已于 2026-12-12 整体删除，
 *    只保留 BLE 一条链路，因此这里不再持有 token。
 */
object AppContainer {

    @Volatile
    private var instance: Instance? = null

    fun get(context: Context): Instance = instance ?: synchronized(this) {
        instance ?: Instance(context.applicationContext).also { instance = it }
    }

    class Instance(private val appContext: Context) {
        val db: KeyFerryDatabase = Room.databaseBuilder(
            appContext, KeyFerryDatabase::class.java, "keyferry.db"
        ).build()

        val logger = Logger(db.logDao())
        val settings = Settings(appContext)
        val seq = SeqRepository(appContext)

        val ble: Transport = BleTransport(appContext)
        val links = LinkManager(ble)

        // 🔴 把持久化的访问密钥同步给 BleTransport：每次连接后自动 auth。
        private val bg = kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)
        init {
            // 连接时同步读一次持久化密钥（消除启动竞态）
            (ble as? BleTransport)?.keyReader = { settings.ctrlKey.first() }
            // 运行时继续跟踪修改
            bg.launch {
                settings.ctrlKey.collect { k -> (ble as? BleTransport)?.ctrlKey = k }
            }
        }
    }
}
