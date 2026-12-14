package com.keyferry.app.share

import android.content.Context
import com.keyferry.app.AppContainer
import com.keyferry.app.encode.InputMethod
import com.keyferry.app.log.ErrorCodes
import com.keyferry.app.log.EventCodes
import com.keyferry.app.transport.BleTransport
import com.keyferry.app.transport.Frame
import com.keyferry.app.ui.screen.DIRECT_TPL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/**
 * 分享直达的后台发送器：不打开任何界面，发送完只回一个结果。
 *
 * 发送路径与 HomeScreen 完全一致（两处必须同源，否则会出现「主屏能发、分享发不了」）：
 *   按当前「输入方式」编码 → 下发直接输入模板 → 发帧 → 等 READY → go()。
 *
 * 摆渡/CMD/Helper 三档已删除，直接输入（GBK/VUC/UNICODE）仍可用，
 * 脚本串口 / 脚本 U 盘两种模式仍保留。
 * 所以这里也用 InputMethod.encode，模板固定 DIRECT_TPL。
 *
 * 🔴 文本不落盘、不进日志、不写通知；正文只在本函数的内存里。
 */
object ShareSender {

    sealed interface Outcome {
        data class Sent(val seq: Long) : Outcome
        data class Rejected(val reason: String) : Outcome
        data class Failed(val reason: String) : Outcome
    }

    /**
     * @param overrideMethod 指定输入方式（不给则用设置里的当前方式）。
     *        「录入脚本」固定用 GBK，不受首页选择影响。
     */
    suspend fun send(
        context: Context,
        text: String,
        overrideMethod: InputMethod? = null,
    ): Outcome = withContext(Dispatchers.IO) {
        val c = AppContainer.get(context)
        if (text.isBlank()) return@withContext Outcome.Rejected("文本为空")

        val maxLen = c.settings.maxLen.first()
        val method = overrideMethod ?: InputMethod.fromKey(c.settings.altEnc.first())
        val encoded = method.encode(text, maxLen)
            ?: return@withContext Outcome.Rejected("无法用「${method.label}」编码（超长或含 bmp 外字符/emoji）")
        val payload = encoded.toByteArray(Charsets.UTF_8)
        if (payload.isEmpty()) return@withContext Outcome.Rejected("没有可发送的文本")
        if (payload.size > maxLen) {
            c.logger.append(
                "W", EventCodes.GENERIC_ERROR, "ble", 0,
                payload.size.toLong(), 0, ErrorCodes.TOO_LONG.toLong(), 0
            )
            return@withContext Outcome.Rejected("超过 $maxLen 字节上限")
        }

        val seq = c.seq.next()
        val mode = Frame.MODE_A
        val frame = Frame.build(seq, mode, payload, maxLen)

        val transport = runCatching { c.links.ensureConnected() }.getOrNull()
        if (transport == null) {
            c.logger.append(
                "E", EventCodes.LINK_FAILED, "ble", seq,
                payload.size.toLong(), 0, ErrorCodes.BLE_DISCONNECTED.toLong(), 0
            )
            return@withContext Outcome.Failed("设备未连接")
        }

        val result = runCatching {
            // 1. 下发直接输入模板（脚本模式不需要模板）
            if (method != InputMethod.SCRIPT && method != InputMethod.UDISK) {
                transport.setConfig("keyseq_tpl", DIRECT_TPL).getOrThrow()
            }
            // 2. 发内容帧
            transport.sendText(frame, seq, mode).getOrThrow()
            // 3. 等设备确认落盘
            if (transport is BleTransport) transport.awaitReady(seq).getOrThrow()
            // 4. 触发执行：脚本串口走 script 命令，脚本 U 盘只写 KF.txt，其余走 go
            when (method) {
                InputMethod.SCRIPT -> transport.sendCommand("""{"c":"script"}""").getOrThrow()
                InputMethod.UDISK -> { /* 脚本 U 盘：仅写 KF.txt，电脑脚本负责粘贴 */ }
                else -> transport.go().getOrThrow()
            }
        }

        result.fold(
            onSuccess = {
                c.logger.append("I", EventCodes.ENTER_READY, "ble", seq, payload.size.toLong(), 0, 0, 0)
                Outcome.Sent(seq)
            },
            onFailure = { e ->
                c.logger.append(
                    "E", EventCodes.GENERIC_ERROR, "ble", seq,
                    payload.size.toLong(), 0, ErrorCodes.UNKNOWN.toLong(), 0
                )
                Outcome.Failed(e.message ?: "发送失败")
            },
        )
    }
}
