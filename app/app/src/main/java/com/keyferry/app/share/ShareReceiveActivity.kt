package com.keyferry.app.share

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.core.content.ContextCompat
import com.keyferry.app.service.BleForegroundService

/**
 * 分享直达入口：完全无界面（透明主题 + 无窗口动画 + 不进最近任务）。
 *
 * 用户在任意 App 选中文本 → 分享 → 选 KeyFerry，系统拉起本 Activity：
 * 先检查运行时权限，再把文本交给前台服务后台发送，然后 finish()，
 * 不打开主界面、不停留、不留任务。
 *
 * 同时注册 ACTION_SEND（分享面板）与 ACTION_PROCESS_TEXT（选中文本浮动菜单）。
 *
 * v0.9.3 修复：分享路径不再绕过权限申请；缺权限时直接结束（不弹 Toast）。
 */
class ShareReceiveActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val readonly = intent?.getBooleanExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, false) ?: false
        val text = when (intent?.action) {
            Intent.ACTION_SEND -> (intent.getCharSequenceExtra(Intent.EXTRA_TEXT)
                ?: intent.getCharSequenceExtra(Intent.EXTRA_SUBJECT))?.toString()
            Intent.ACTION_PROCESS_TEXT -> intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString()
            else -> null
        }

        if (text.isNullOrBlank()) {
            finishTransparently()
            return
        }

        // 权限只在 MainActivity 申请过；首次从别的 App 分享时这里必然缺权限
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT)
            != PackageManager.PERMISSION_GRANTED
        ) {
            finishTransparently()
            return
        }

        // PROCESS_TEXT 只读时只转发，不提供替换/编辑；本 App 从不返回替换文本
        if (readonly) setResult(RESULT_CANCELED)

        val service = Intent(this, BleForegroundService::class.java).apply {
            action = BleForegroundService.ACTION_SHARE_SEND
            putExtra(BleForegroundService.EXTRA_SHARE_TEXT, text)
        }
        // Android 12+ 后台 FGS 限制、Service 端异常都可能发生，必须兜住；
        // 失败时不弹任何 Toast（用户要求：程序内不弹 Toast）。
        try {
            startForegroundService(service)
        } catch (_: Exception) {
            // 忽略：不弹 Toast
        }

        // 成功时结果提示由前台服务发；本 Activity 只负责转交并立刻消失
        finishTransparently()
    }

    private fun finishTransparently() {
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }
}
