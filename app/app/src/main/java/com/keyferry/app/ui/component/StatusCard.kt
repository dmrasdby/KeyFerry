package com.keyferry.app.ui.component

import androidx.compose.material3.FilledTonalButton
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.keyferry.app.transport.DeviceStatus

/**
 * 主屏状态条：只显示来自设备 STATUS 的真实数据。
 *
 * v0.9.3 修复（真机审查 P0/P1）：
 * - 不再硬编码「主机活跃」「BLE」等假数据误导用户
 * - 从大卡 + 5 行文字压成一行状态条，把主操作让给输入框与发送按钮
 * - 未连接时明确显示「未连接」，而不是伪装成已连接
 */
@Composable
fun StatusCard(
    connected: Boolean,
    status: DeviceStatus,
    modifier: Modifier = Modifier,
    /** 连上了但设备已上锁、未认证：不能发送，需要填密钥。 */
    locked: Boolean = false,
    /** 「需密钥」时点一下的状态条（跳去设置）。 */
    onClickLocked: (() -> Unit)? = null,
    /** 未连接时显示的「重新连接」回调；为 null 则不显示按钮。 */
    onReconnect: (() -> Unit)? = null,
    /** 正在连接中（按钮显示「连接中…」并禁用）。 */
    connecting: Boolean = false,
) {
    val headline = when {
        locked -> "已连接 · 需密钥"
        !connected -> "未连接设备"
        status.err != 0 -> "设备错误 ${status.err}"
        status.ready > 0 -> "已就绪"
        else -> "已连接 · 待发送"
    }
    val usbText = when (status.usb) {
        "active" -> "主机活跃"
        "suspend" -> "已挂起"
        "detached" -> "未连接"
        "enum" -> "已连接"
        else -> "未连接"
    }

    // 未连接时整条可点=重新连接；被锁时整条可点=去填密钥。交互一致，不用在小按钮上瞄。
    val clickable = when {
        locked && onClickLocked != null -> Modifier.clickable { onClickLocked() }
        !connected && onReconnect != null && !connecting -> Modifier.clickable { onReconnect() }
        else -> Modifier
    }
    Surface(
        modifier = modifier.fillMaxWidth().then(clickable),
        shape = MaterialTheme.shapes.medium,
        color = when {
            locked -> MaterialTheme.colorScheme.errorContainer
            !connected -> MaterialTheme.colorScheme.surfaceVariant
            else -> MaterialTheme.colorScheme.surfaceVariant
        },
        contentColor = when {
            locked -> MaterialTheme.colorScheme.onErrorContainer
            !connected -> MaterialTheme.colorScheme.onSurfaceVariant
            else -> MaterialTheme.colorScheme.onSurfaceVariant
        },
    ) {
        Row(
            Modifier.padding(horizontal = 16.dp, vertical = 12.dp)
                .semantics { contentDescription = "设备状态：$headline，USB $usbText" },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(Modifier.weight(1f)) {
                Text(headline, style = MaterialTheme.typography.titleMedium)
                when {
                    locked -> Text(
                        "点此填入访问密钥",
                        style = MaterialTheme.typography.labelSmall,
                    )
                    !connected -> Text(
                        if (connecting) "正在搜索 KeyFerry…" else "点此重新连接",
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
            }
            if (!connected && onReconnect != null) {
                // 未连接：右侧只放一个紧凑的「重连」按钮（整条也可点，双保险）
                FilledTonalButton(
                    onClick = onReconnect,
                    enabled = !connecting,
                    modifier = Modifier.height(34.dp),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 0.dp),
                ) {
                    Text(
                        if (connecting) "连接中…" else "重新连接",
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            } else {
                // 已连接：右侧显示 USB 状态 + 固件版本
                Column(horizontalAlignment = Alignment.End) {
                    Text("USB · $usbText", style = MaterialTheme.typography.labelMedium)
                    if (status.fw.isNotEmpty()) {
                        Text("固件 ${status.fw}", style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
        }
    }
}
