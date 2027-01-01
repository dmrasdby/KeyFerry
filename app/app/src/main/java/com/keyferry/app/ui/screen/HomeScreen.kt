package com.keyferry.app.ui.screen

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.keyferry.app.AppContainer
import com.keyferry.app.R
import com.keyferry.app.data.Settings
import com.keyferry.app.encode.InputMethod
import com.keyferry.app.log.ErrorCodes
import com.keyferry.app.log.EventCodes
import com.keyferry.app.transport.BleTransport
import com.keyferry.app.transport.DeviceStatus
import com.keyferry.app.transport.Frame
import com.keyferry.app.transport.Transport
import com.keyferry.app.ui.component.ChoiceRow
import com.keyferry.app.ui.component.PresetStrip
import com.keyferry.app.ui.component.SpecialKeyPickerDialog
import com.keyferry.app.ui.component.StatusCard
import com.keyferry.app.ui.component.InputMethodDropdown
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 直接输入模板：等 400ms 让目标窗口取焦点，然后把「已编码的 ASCII 指令流」逐字敲出。
 * 必须与固件 protocol.h 的 KF_KEYSEQ_TPL_P4 保持一致；分享直达（ShareSender）也用它。
 *
 * 🔴 与旧版 `Ctrl+Space|W800|{payload}` 不同：不再尝试用设备发 Ctrl+Space 切输入法
 *    （物理扫描码才能切，HID 报告切不了），IME 状态由用户自己按当前「输入方式」准备：
 *    GBK/UNICODE 用英文输入法，VUC 用微软拼音中文态。
 */
const val DIRECT_TPL = "W400|{payload_direct}"

/**
 * 高频主路径：紧凑状态条 + 输入方式 + 大输入框 + 单一主按钮 + 常用文本条。
 *
 * v0.9.52 重构（2026-12-13）：
 * - 工作模式收敛成「输入方式」三选一（GBK / VUC / UNICODE），全部走直接输入。
 * - 删除 CMD安装/CMD盘符/Helper 三档、盘符选择、U 盘开关等相关逻辑。
 * - 发送路径抽出为 [doSend]，既供「发送」按钮，也供设置页「一键测试」自动触发。
 *
 * 🔴 读剪贴板只在用户点按钮时发生，绝不后台监听（Android 10+ 禁止）。
 */
@Composable
fun HomeScreen(
    snackbar: SnackbarHostState,
    scope: CoroutineScope,
    reduceMotion: Boolean,
    text: androidx.compose.ui.text.input.TextFieldValue,
    onTextChange: (androidx.compose.ui.text.input.TextFieldValue) -> Unit,
    /** 「需密钥」时跳到设置。 */
    onRequestKey: () -> Unit = {},
    /** 由 AppNav 统一维护的连接状态（响应式）。 */
    linkState: Transport.LinkState = Transport.LinkState.DISCONNECTED,
) {
    val context = LocalContext.current
    val container = remember { AppContainer.get(context) }
    val clipboard = LocalClipboardManager.current
    val localScope = rememberCoroutineScope()

    val connected = linkState != Transport.LinkState.DISCONNECTED
    val linkLocked = linkState == Transport.LinkState.LOCKED
    var connecting by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf(DeviceStatus()) }
    var busy by remember { mutableStateOf(false) }
    // 设备端正在逐字敲（go 之后还会持续输入一段时间）。用来显示「停止」按钮。
    var typing by remember { mutableStateOf(false) }
    var showAdd by remember { mutableStateOf(false) }
    fun doInsert(name: String) {
        val newStr = text.text + "{" + name + "}"
        onTextChange(
            androidx.compose.ui.text.input.TextFieldValue(
                newStr, androidx.compose.ui.text.TextRange(newStr.length)
            )
        )
        showAdd = false
    }

    val readInteraction = remember { MutableInteractionSource() }
    val sendInteraction = remember { MutableInteractionSource() }

    // 用设备真实的 keyseq busy 状态驱动「停止」按钮。
    LaunchedEffect(connected) {
        var tick = 0
        while (connected) {
            val bt = container.ble as? BleTransport
            if (bt != null) {
                if (tick % 4 == 0) runCatching { bt.readStatusOnce() }
                val st = bt.currentStatus()
                typing = st.busy
                status = st
            }
            tick++
            delay(500)
        }
        typing = false
    }

    LaunchedEffect(linkState) {
        runCatching {
            (container.ble as? BleTransport)?.let { status = it.currentStatus() }
        }
    }

    // 首次依次出场
    var enterTrigger by remember { mutableFloatStateOf(if (reduceMotion) 1f else 0f) }
    LaunchedEffect(Unit) { enterTrigger = 1f }
    val a0 = enterAlpha(enterTrigger, 0, reduceMotion)
    val a1 = enterAlpha(enterTrigger, 1, reduceMotion)
    val a2 = enterAlpha(enterTrigger, 2, reduceMotion)
    val a3 = enterAlpha(enterTrigger, 3, reduceMotion)

    val bytes = text.text.toByteArray(Charsets.UTF_8)
    val maxLen by container.settings.maxLen.collectAsState(initial = Frame.MAX_LEN_DEFAULT)

    // 输入方式（脚本串口 / 脚本U盘 / GBK / Unicode / VUC），存 alt_enc 键。
    val inputMethodKey by container.settings.altEnc.collectAsState(initial = Settings.DEFAULT_ALT_ENC)
    val inputMethod = InputMethod.fromKey(inputMethodKey)

    // 按键间隔 / 换行方式 / 特殊键延迟：连接后各下发一次。
    val keyDelay by container.settings.keyDelay.collectAsState(initial = Settings.DEFAULT_KEY_DELAY)
    LaunchedEffect(keyDelay, connected) {
        if (connected) runCatching {
            container.links.ensureConnected().setConfig("key_delay", keyDelay.toString())
        }
    }
    val newlineMode by container.settings.newlineMode.collectAsState(initial = Settings.DEFAULT_NEWLINE_MODE)
    LaunchedEffect(newlineMode, connected) {
        if (connected) runCatching {
            container.links.ensureConnected().setConfig("newline_mode", newlineMode)
        }
    }
    val specialDelay by container.settings.specialDelay.collectAsState(initial = Settings.DEFAULT_SPECIAL_DELAY)
    LaunchedEffect(specialDelay, connected) {
        if (connected) runCatching {
            container.links.ensureConnected().setConfig("special_delay", specialDelay.toString())
        }
    }

    val overLimit = bytes.size > maxLen

    // ---- 发送核心：可被「发送」按钮与「一键测试」共用 ----
    val doSend: () -> Unit = send@{
        if (typing) {
            localScope.launch {
                runCatching { container.links.ensureConnected().sendCommand("""{"c":"cancel"}""") }
                snackbar.showSnackbar("已请求停止输入")
            }
            return@send
        }
        if (busy) return@send
        if (linkLocked) {
            localScope.launch { snackbar.showSnackbar("设备已上锁，请先在 设置→设备→访问控制 填入密钥") }
            onRequestKey()
            return@send
        }
        // 按当前输入方式编码成纯 ASCII 指令流。编码失败（超长 / emoji 等编不了）直接拒绝。
        val encoded = inputMethod.encode(text.text, maxLen)
        if (encoded == null) {
            localScope.launch {
                snackbar.showSnackbar("无法用「${inputMethod.label}」编码（可能超长或含 bmp 外字符/emoji）")
            }
            return@send
        }
        val payload = encoded.toByteArray(Charsets.UTF_8)
        if (payload.isEmpty()) {
            localScope.launch { snackbar.showSnackbar("没有可发送的文本") }
            return@send
        }
        if (payload.size > maxLen) {
            localScope.launch { snackbar.showSnackbar("编码后超过 $maxLen 字节上限，已拒绝发送") }
            return@send
        }
        busy = true
        localScope.launch {
            var logSeq = 0L
            var logLen = 0L
            val outcome = runCatching {
                val seq = container.seq.next()
                logSeq = seq
                logLen = payload.size.toLong()
                val mode = Frame.MODE_A
                val frame = Frame.build(seq, mode, payload, maxLen)
                val t = container.links.ensureConnected()
                if (inputMethod != InputMethod.SCRIPT && inputMethod != InputMethod.UDISK) {
                    t.setConfig("keyseq_tpl", Settings.KEYSEQ_TPL_P4).getOrThrow()
                }
                t.sendText(frame, seq, mode).getOrThrow()
                container.logger.append(
                    "I", EventCodes.ENTER_READY, "ble",
                    seq, payload.size.toLong(), 0, 0, 0
                )
                if (t is BleTransport) status = t.awaitReady(seq).getOrThrow()
                status = status.copy(ready = seq)
                when (inputMethod) {
                    InputMethod.SCRIPT -> {
                        /* 脚本模式：文本经 CDC 交电脑整段粘贴，{特殊键} 由设备用 HID 直发 */
                        t.sendCommand("""{"c":"script"}""").getOrThrow()
                        "已发送，电脑正在粘贴…"
                    }
                    InputMethod.UDISK -> {
                        /* U盘模式：设备已把文本写进 KF.txt，电脑 U盘脚本负责粘贴 */
                        "已写入 U 盘 KF.txt，电脑脚本会粘贴"
                    }
                    else -> {
                        t.go().getOrThrow()
                        "已发送，设备正在输入…"
                    }
                }
            }.getOrElse { e ->
                container.logger.append(
                    "E", EventCodes.GENERIC_ERROR, "ble",
                    logSeq, logLen, 0, ErrorCodes.UNKNOWN.toLong(), 0
                )
                val bt = container.ble as? BleTransport
                if (bt?.linkState == Transport.LinkState.LOCKED) {
                    "发送失败：设备已上锁，请先在 设置→设备→访问控制 填入密钥"
                } else "发送失败：${e.message}"
            }
            busy = false
            snackbar.showSnackbar(outcome)
        }
    }

    Column(Modifier.fillMaxSize().padding(horizontal = 20.dp)) {
        Column(
            Modifier.padding(top = 10.dp),
            verticalArrangement = Arrangement.spacedBy(11.dp),
        ) {
            StatusCard(
                connected = connected,
                status = status,
                locked = linkLocked,
                onClickLocked = onRequestKey,
                connecting = connecting,
                onReconnect = {
                    if (!connecting) {
                        connecting = true
                        localScope.launch {
                            val r = runCatching { container.links.reconnect() }
                            val ok = r.isSuccess && r.getOrNull()?.isSuccess == true
                            connecting = false
                            snackbar.showSnackbar(
                                if (ok) "已连接"
                                else "未找到 KeyFerry：请确认设备已上电、没被别的手机连着"
                            )
                        }
                    }
                },
                modifier = Modifier.graphicsLayer { alpha = a0; translationY = (1f - a0) * 18f },
            )

            // 输入方式：胶囊下拉。切换时同步设备 USB 模式：脚本U盘→U盘，其余→串口。
            Column(Modifier.graphicsLayer { alpha = a1 }) {
                InputMethodDropdown(
                    selected = inputMethod,
                    modifier = Modifier.fillMaxWidth(),
                    onPick = { m ->
                        localScope.launch {
                            container.settings.setString("alt_enc", m.key)
                            val want = if (m == InputMethod.UDISK) "msc" else "cdc"
                            runCatching {
                                container.links.ensureConnected()
                                    .sendCommand("""{"c":"usb_mode","v":"$want"}""")
                            }
                        }
                    },
                )
            }
        }

        Column(
            Modifier.weight(1f).padding(top = 11.dp).graphicsLayer { alpha = a1 },
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Text(
                    "待搬运文本",
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    "${text.text.length} 字符 · ${bytes.size} / $maxLen 字节",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (overLimit) MaterialTheme.colorScheme.error
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            OutlinedTextField(
                value = text,
                onValueChange = onTextChange,
                placeholder = { Text("粘贴或输入要送到电脑的文字…") },
                supportingText = if (overLimit) {
                    { Text("已超上限 ${bytes.size - maxLen} 字节 —— 发送会被拒绝") }
                } else null,
                isError = overLimit,
                modifier = Modifier.fillMaxWidth().weight(1f),
            )
        }

        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())

        val presetFlow = remember { container.db.presetDao().observeAll() }
        val presets by presetFlow.collectAsState(initial = emptyList())
        if (presets.isNotEmpty()) {
            PresetStrip(
                titles = presets.take(3).map { it.title },
                onPick = { picked ->
                    presets.firstOrNull { it.title == picked }?.let {
                        onTextChange(
                            androidx.compose.ui.text.input.TextFieldValue(
                                it.content,
                                androidx.compose.ui.text.TextRange(it.content.length)
                            )
                        )
                    }
                },
                modifier = Modifier.padding(top = 12.dp).graphicsLayer { alpha = a3 },
            )
        }

        Row(
            Modifier.fillMaxWidth().padding(top = if (presets.isNotEmpty()) 2.dp else 12.dp)
                .graphicsLayer { alpha = a2 },
            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
            horizontalArrangement = Arrangement.End,
        ) {
            TextButton(onClick = { showAdd = true }) { Text("添加") }
            Spacer(Modifier.weight(1f))
            TextButton(
                onClick = {
                    val got = clipboard.getText()?.text.orEmpty()
                    if (got.isNotEmpty()) onTextChange(
                        androidx.compose.ui.text.input.TextFieldValue(
                            got, androidx.compose.ui.text.TextRange(got.length)
                        )
                    )
                    else localScope.launch { snackbar.showSnackbar("剪贴板为空") }
                },
                interactionSource = readInteraction,
            ) { Text(stringResource(R.string.action_read_clipboard)) }

            TextButton(onClick = {
                onTextChange(androidx.compose.ui.text.input.TextFieldValue(""))
            }) { Text("清空") }

            Button(
                onClick = { doSend() },
                interactionSource = sendInteraction,
                enabled = !busy,
                modifier = Modifier.height(48.dp).pressScale(reduceMotion, sendInteraction),
            ) { Text(if (busy || typing) "发送中" else stringResource(R.string.action_send)) }
        }

        if (showAdd) {
            SpecialKeyPickerDialog(
                onDismiss = { showAdd = false },
                onInsert = { name -> doInsert(name) },
            )
        }
    }
}

/** 首次出场：每项延迟 index×60ms，reduceMotion 时直接到位。 */
@Composable
private fun enterAlpha(trigger: Float, index: Int, reduceMotion: Boolean): Float {
    val animated by animateFloatAsState(
        targetValue = trigger,
        animationSpec = if (reduceMotion) tween(0)
        else tween(durationMillis = 260, delayMillis = index * 40, easing = FastOutSlowInEasing),
        label = "enter_$index",
    )
    return animated
}

/** 主操作按压反馈：只做视觉缩放。 */
@Composable
private fun Modifier.pressScale(
    reduceMotion: Boolean,
    interaction: MutableInteractionSource,
): Modifier {
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed && !reduceMotion) 0.96f else 1f,
        animationSpec = if (reduceMotion) tween(0)
        else spring(dampingRatio = 0.85f, stiffness = Spring.StiffnessMedium),
        label = "press_scale",
    )
    return this.then(Modifier.graphicsLayer { scaleX = scale; scaleY = scale })
}
