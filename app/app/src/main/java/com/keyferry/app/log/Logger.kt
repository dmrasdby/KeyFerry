package com.keyferry.app.log

import com.keyferry.app.data.LogDao
import com.keyferry.app.data.LogEntry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * App 侧日志。🔴 签名里只有契约 §6 白名单字段，
 * 绝不接收 text / content / payload / title / wifi_pass / token。
 *
 * 日志始终开启，只有「查看 / 导出 / 清空」，不提供关闭记录或记录正文的开关。
 * v0.9.3：清空动作本身留一条 LOG_CLEAR 审计记录（UI 已如此承诺）。
 */
class Logger(
    private val dao: LogDao,
    private val scope: CoroutineScope = CoroutineScope(Dispatchers.IO + kotlinx.coroutines.SupervisorJob()),
) {
    fun append(
        lv: String,
        code: Int,
        link: String,
        seq: Long = 0,
        len: Long = 0,
        ms: Long = 0,
        a1: Long = 0,
        a2: Long = 0,
    ) {
        val rec = LogEntry(
            ts = android.os.SystemClock.uptimeMillis(),
            lv = lv,
            code = code,
            link = link,
            seq = seq,
            len = len,
            ms = ms,
            a1 = a1,
            a2 = a2,
        )
        scope.launch { dao.insert(rec) }
    }

    fun clear() {
        scope.launch {
            dao.clear()
            // 清空动作本身留一条记录，便于审计
            dao.insert(
                LogEntry(
                    ts = android.os.SystemClock.uptimeMillis(),
                    lv = "I", code = EventCodes.LOG_CLEAR, link = "app",
                    seq = 0, len = 0, ms = 0, a1 = 0, a2 = 0,
                )
            )
        }
    }
}
