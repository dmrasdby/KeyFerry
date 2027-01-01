package com.keyferry.app.share

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private val Context.seqStore: DataStore<Preferences> by preferencesDataStore("keyferry_seq")

/**
 * 全应用**唯一**的递增序号来源。
 *
 * 修掉上一版两套 seq 互不相干、并发分享撞号的问题：
 * 主屏发送、分享直达都从这里取号；DataStore 的 edit 是事务性的，
 * 再叠一层 Mutex 保证并发调用也严格递增（契约 §1：seq > last_seq）。
 *
 * 取号即提交，失败不回退（固件只要求严格递增，跳号合法）。
 */
class SeqRepository(private val context: Context) {

    private val mutex = Mutex()
    private val key = longPreferencesKey("last_seq")

    suspend fun next(): Long = mutex.withLock {
        var value = 0L
        context.seqStore.edit { prefs ->
            val saved = prefs[key] ?: 0L
            // 🔴 起点用「当前秒级时间戳」而不是 1（2026-12-12 修）：
            //    固件按 seq > last_seq 严格递增来拒绝重放。若 App 清数据后 seq 从 1 重新开始，
            //    而设备 last_seq 还停在旧的大值，之后每一次发送都会被判「未递增」拒绝
            //    （GATT 0x0E），表现为「显示已连接、一发就失败」，且只能重刷固件才恢复。
            //    用时间戳做基准：清数据后新 seq 必然大于历史值，彻底避免倒退。
            val base = if (saved <= 0L) {
                (System.currentTimeMillis() / 1000L) and 0x7FFFFFFFL
            } else saved
            value = base + 1L
            if (value > 0xFFFFFFFFL) {
                throw IllegalStateException("序号已用尽，请重启设备后重试")
            }
            prefs[key] = value
        }
        value
    }
}
