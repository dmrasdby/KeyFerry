package com.keyferry.app.ui.component

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/**
 * 工作模式：设备用什么办法把内容送进电脑。
 *
 * 用户可见的名字刻意不用 P1~P4 —— 编号看不出条件，改名后一眼能对号入座：
 *
 * | 模式 | 设备做什么 | 需要 |
 * |---|---|---|
 * | 直接输入 | 逐字敲（中文走 Alt 码），不弹窗不输命令 | 无（默认） |
 * | CMD安装 | 敲 kf7x9（5 字符命令） | 允许U盘、安装 KeyFerry-setup.cmd |
 * | CMD盘符 | 敲 E:\CLIP.CMD（完整路径） | 允许U盘、盘符设置正确 |
 * | Helper运行 | 发四键热键，由助手接住 | 允许U盘、安装 KeyFerry-helper.exe |
 *
 * 🔴 不提供「串口」模式：
 *   它要求电脑上装助手，而禁用 U 盘的环境基本也会禁装第三方软件 ——
 *   前提自相矛盾，在它声称的场景里根本走不通。
 */
enum class WorkMode(
    /** 存进配置和固件的值，与固件 protocol.h 的 P1..P4 严格一致。 */
    val key: String,
    /** 显示名。 */
    val label: String,
    /** 一句话说清需要什么（只写需求，不写速度）。 */
    val requires: String,
) {
    /** 直接输入（默认）。放第一位 —— 零安装零依赖，是日常首选。
     * 设备逐字敲，中文走 Alt+小键盘十进制码 —— 不弹窗、不输命令、不碰剪贴板。
     * 🔴 唯一的「尽力而为」项：Alt 码按系统代码页解释，不同程序可能不一致。 */
    DIRECT(
        key = "P4",
        label = "直接输入",
        requires = "什么都不用装（中文可能需切编码）",
    ),
    CMD_INSTALL(
        key = "P1",
        label = "CMD安装",
        requires = "允许U盘、安装 KeyFerry-setup.cmd",
    ),
    CMD_DRIVE(
        key = "P2",
        label = "CMD盘符",
        requires = "允许U盘、盘符设置正确",
    ),
    HELPER(
        key = "P3",
        label = "Helper运行",
        requires = "允许U盘、安装 KeyFerry-helper.exe",
    ),
    ;

    companion object {
        /** 默认模式：直接输入。零安装、零依赖，插上就能用。 */
        val DEFAULT = DIRECT

        /** 按 key 找。未知值（含已删除的旧编号）回落到默认。 */
        fun fromKey(key: String?): WorkMode =
            entries.firstOrNull { it.key == key } ?: DEFAULT

    }
}

/**
 * 首页的工作模式下拉。
 *
 * 收起时显示「工作模式：CMD安装」+ 当前模式的「需要」那行；
 * 展开后每项两行：模式名 + 需要什么。
 *
 * 🔴 为什么放在首页而不是设置页：
 *   这是每次发送都要用的选择（换台电脑就得换模式），
 *   藏在设置里要多点两层。设置页那份已删除，避免两处各存一份。
 */
@Composable
fun WorkModeSelector(
    current: WorkMode,
    onPick: (WorkMode) -> Unit,
    modifier: Modifier = Modifier,
) {
    var expanded by remember { mutableStateOf(false) }

    Column(modifier.fillMaxWidth()) {
        Surface(
            shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.surfaceVariant,
            onClick = { expanded = true },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        "工作模式：${current.label}",
                        style = MaterialTheme.typography.titleSmall,
                    )
                    Text(
                        "需要：${current.requires}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Icon(
                    Icons.Filled.ArrowDropDown,
                    contentDescription = "选择工作模式",
                    modifier = Modifier.size(20.dp),
                )
            }
        }

        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            modifier = Modifier.fillMaxWidth(0.92f),
        ) {
            WorkMode.entries.forEach { mode ->
                DropdownMenuItem(
                    text = {
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(mode.label, style = MaterialTheme.typography.bodyMedium)
                            Text(
                                "需要：${mode.requires}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    },
                    onClick = {
                        expanded = false
                        if (mode != current) { onPick(mode) }
                    },
                )
            }
        }
    }
}
