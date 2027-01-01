package com.keyferry.app.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.keyferry.app.MainActivity
import com.keyferry.app.R
import com.keyferry.app.share.ShareSender
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * connectedDevice 前台服务：既保持 BLE 连接，也承接「分享直达」的后台发送。
 *
 * v0.9.3 修复（真机审查 P0/P1）：
 * - startForeground 移到 onStartCommand，用 ServiceCompat 显式传 FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
 * - Service 端自己 try/catch，Activity 侧兜不住的异常在这里兜
 * - 返回 START_REDELIVER_INTENT，进程被杀后系统重投 Intent，不丢后台任务
 * - 通知加 PendingIntent，用户能从通知回 App
 *
 * 🔴 通知与 Toast 都不显示文本内容，只有状态与结果（日志红线）。
 * 🔴 分享文本只经 Intent extra 传给本服务，不落盘、不进日志、不写通知。
 */
class BleForegroundService : Service() {

    companion object {
        const val CHANNEL_ID = "keyferry_link"
        const val NOTIFICATION_ID = 1
        const val ACTION_SHARE_SEND = "com.keyferry.app.action.SHARE_SEND"
        const val EXTRA_SHARE_TEXT = "share_text"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 先起前台，异常在 Service 端兜住；不能用旧的两参数隐式类型
        if (!startForegroundSafely("已就绪")) {
            stopSelfResult(startId)
            return START_NOT_STICKY
        }

        if (intent?.action == ACTION_SHARE_SEND) {
            // 权限检查：分享路径绕过了 MainActivity 的申请，缺权限时不能硬发
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT)
                != android.content.pm.PackageManager.PERMISSION_GRANTED
            ) {
                stopSelfResult(startId)
                return START_NOT_STICKY
            }

            val text = intent.getStringExtra(EXTRA_SHARE_TEXT).orEmpty()
            scope.launch {
                when (val outcome = ShareSender.send(applicationContext, text)) {
                    is ShareSender.Outcome.Sent -> {
                        updateNotification("已发送 #${outcome.seq}")
                    }
                    is ShareSender.Outcome.Rejected -> {
                        updateNotification("已拒绝")
                    }
                    is ShareSender.Outcome.Failed -> {
                        updateNotification("发送失败")
                    }
                }
                stopSelfResult(startId)
            }
        }
        // 进程被杀后系统重投 Intent；正文不落盘，符合日志红线
        return START_REDELIVER_INTENT
    }

    private fun startForegroundSafely(status: String): Boolean = try {
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildNotification(status),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0,
        )
        true
    } catch (e: Exception) {
        false
    }

    private fun updateNotification(status: String) {
        runCatching {
            getSystemService(NotificationManager::class.java)
                .notify(NOTIFICATION_ID, buildNotification(status))
        }
    }

    private fun buildNotification(status: String): Notification {
        val intent = Intent(this, MainActivity::class.java)
        val pi = PendingIntent.getActivity(
            this, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setContentTitle("KeyFerry · $status")
            .setContentText("保持蓝牙连接以随时搬运文本")
            .setContentIntent(pi)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setOngoing(true)
            .build()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID, "连接保活", NotificationManager.IMPORTANCE_LOW
            ).apply { description = "保持与 KeyFerry 的 BLE 连接" }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
