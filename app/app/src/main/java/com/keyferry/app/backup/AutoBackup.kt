package com.keyferry.app.backup

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.keyferry.app.AppContainer
import com.keyferry.app.data.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * WebDAV 自动备份：固定周期 [MODE_OPTIONS]（关闭 / 4h / 8h / 24h / 48h），默认 24h。
 *
 * 不使用 WorkManager（离线构建无该依赖），改用 AlarmManager 单次闹钟：
 * 每次执行完（无论成败）按「上次完成时间 + 周期」排下一次；开机和 App 回前台时校正/补跑。
 * Doze 或厂商省电可能让闹钟延后，属系统限制，靠回前台补跑兜底。
 */
object AutoBackup {

    const val MODE_OFF = Settings.AUTO_MODE_OFF
    val MODE_OPTIONS = Settings.AUTO_MODE_OPTIONS

    private const val ACTION_AUTO_BACKUP = "com.keyferry.app.action.AUTO_BACKUP"
    private const val REQUEST_CODE = 4201
    private const val AUTO_TIMEOUT_MS = 9_000L
    private const val DUPLICATE_RUN_WINDOW_MS = 10_000L

    /** 串行化前台补跑、闹钟执行与重排闹钟，避免两处同时触发上传。 */
    private val lock = Mutex()

    fun hoursOf(mode: String): Long? = when (mode) {
        "4h" -> 4L
        "8h" -> 8L
        "24h" -> 24L
        "48h" -> 48L
        else -> null
    }

    fun labelOf(mode: String): String = when (mode) {
        "4h" -> "每 4 小时"
        "8h" -> "每 8 小时"
        "24h" -> "每 24 小时"
        "48h" -> "每 48 小时"
        else -> "关闭"
    }

    /** 下一次应触发的时刻；关闭/未知模式返回 null。 */
    fun nextTriggerAt(mode: String, lastAt: Long, now: Long): Long? {
        val hours = hoursOf(mode) ?: return null
        val interval = hours * 3_600_000L
        if (lastAt <= 0L) return now + interval
        return maxOf(lastAt + interval, now + 1_000L)
    }

    /** 自动备份是否已到期（从未执行过不算到期，等第一次闹钟）。 */
    fun isOverdue(mode: String, lastAt: Long, now: Long): Boolean {
        val hours = hoursOf(mode) ?: return false
        return lastAt > 0L && now >= lastAt + hours * 3_600_000L
    }

    /** 刚刚完成过一次自动备份（兼容 lastAt=0 的首次闹钟），避免同一时刻重复执行。 */
    fun isRecentRun(lastAt: Long, now: Long): Boolean =
        lastAt > 0L && now >= lastAt && now - lastAt < DUPLICATE_RUN_WINDOW_MS

    private suspend fun isReady(settings: Settings): Boolean =
        BackupRunner.savedSource(settings).first != null

    private fun alarmIntent(context: Context): PendingIntent = PendingIntent.getBroadcast(
        context,
        REQUEST_CODE,
        Intent(context, AutoBackupReceiver::class.java).setAction(ACTION_AUTO_BACKUP),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    /** 按当前已保存的模式与配置重排/取消闹钟。 */
    suspend fun reschedule(context: Context) {
        lock.withLock { rescheduleLocked(context.applicationContext) }
    }

    private suspend fun rescheduleLocked(app: Context) {
        val settings = AppContainer.get(app).settings
        val alarmManager = app.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val pending = alarmIntent(app)
        alarmManager.cancel(pending)
        val mode = settings.autoBackupMode.first()
        hoursOf(mode) ?: return
        if (!isReady(settings)) return
        val lastAt = settings.autoBackupLastAt.first()
        val triggerAt = nextTriggerAt(mode, lastAt, System.currentTimeMillis()) ?: return
        runCatching { alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pending) }
    }

    /** App 回到前台：过期则补跑一次，随后校正闹钟。 */
    suspend fun onAppForeground(context: Context) = lock.withLock {
        val app = context.applicationContext
        val settings = AppContainer.get(app).settings
        val mode = settings.autoBackupMode.first()
        val lastAt = settings.autoBackupLastAt.first()
        if (isOverdue(mode, lastAt, System.currentTimeMillis()) && isReady(settings)) {
            runAutoLocked(app)
        } else {
            rescheduleLocked(app)
        }
    }

    /** 执行一次自动备份并记录结果，然后排下一次。整体 9 秒超时，避免广播超时。 */
    suspend fun runAuto(context: Context) {
        lock.withLock { runAutoLocked(context.applicationContext) }
    }

    private suspend fun runAutoLocked(app: Context) {
        val container = AppContainer.get(app)
        val settings = container.settings
        val lastAt = settings.autoBackupLastAt.first()
        if (isRecentRun(lastAt, System.currentTimeMillis())) {
            rescheduleLocked(app)
            return
        }
        val (source, missing) = BackupRunner.savedSource(settings)
        if (source == null) {
            runCatching { settings.saveAutoBackupResult(false, "自动备份跳过：$missing") }
            rescheduleLocked(app)
            return
        }
        val result = withTimeoutOrNull(AUTO_TIMEOUT_MS) {
            BackupRunner.backup(settings, container.db, source)
        } ?: BackupResult(false, "自动备份超时，将在下个周期重试")
        runCatching { settings.saveAutoBackupResult(result.ok, result.message) }
        rescheduleLocked(app)
    }
}

/** 闹钟触发：走 goAsync 在后台协程执行，完成后结束广播。 */
class AutoBackupReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val pending = goAsync()
        val app = context.applicationContext
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                AutoBackup.runAuto(app)
            } catch (_: Throwable) {
                runCatching { AutoBackup.reschedule(app) }
            } finally {
                pending.finish()
            }
        }
    }
}

/** 开机 / App 更新后重新排期（系统会清掉之前的闹钟）。 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val pending = goAsync()
        val app = context.applicationContext
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                AutoBackup.reschedule(app)
            } catch (_: Throwable) {
                // 排期失败不影响开机
            } finally {
                pending.finish()
            }
        }
    }
}
