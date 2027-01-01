package com.keyferry.app.ui.component

import androidx.compose.material3.Surface
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import com.keyferry.app.encode.DirectTypist

/**
 * 特殊按键选择弹窗（首页「添加」和常用文本编辑页共用）。
 * 修饰键用紧凑 FilterChip（一行可多选）；主键用等宽 KeyGrid。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SpecialKeyPickerDialog(
    onDismiss: () -> Unit,
    onInsert: (String) -> Unit,
) {
    var mods by remember { mutableStateOf<Set<String>>(emptySet()) }
    fun combo(key: String): String {
        val m = DirectTypist.MODIFIERS.filter { mods.contains(it) }
        return (m + key).joinToString("+")
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("添加特殊按键", style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(
                Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    "修饰键（可多选）",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    DirectTypist.MODIFIERS.forEach { m ->
                        val on = mods.contains(m)
                        // 🔴 选中态必须一眼看出：实心主色底 + 对色文字 + 勾号（FilterChip 默认只变淡底色，实测几乎看不出）
                        Surface(
                            shape = MaterialTheme.shapes.small,
                            color = if (on) MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.surface,
                            border = androidx.compose.foundation.BorderStroke(
                                1.dp,
                                if (on) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.outlineVariant,
                            ),
                            onClick = { mods = if (on) mods - m else mods + m },
                        ) {
                            Row(
                                Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                if (on) {
                                    Text(
                                        "✓",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onPrimary,
                                    )
                                }
                                Text(
                                    m,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (on) MaterialTheme.colorScheme.onPrimary
                                            else MaterialTheme.colorScheme.onSurface,
                                )
                            }
                        }
                    }
                }
                Text(
                    "主键（点即插入）",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                KeyGrid(DirectTypist.NAMED_KEYS, 4) { onInsert(combo(it)) }
                KeyGrid(DirectTypist.LETTER_KEYS, 6) { onInsert(combo(it)) }
                KeyGrid(DirectTypist.DIGIT_KEYS, 6) { onInsert(combo(it)) }
                Text(
                    "单击修饰键",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                KeyGrid(DirectTypist.MODIFIERS, 4) { onInsert(it) }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
    )
}

/** 等宽紧凑按键网格：每行 cols 个，缺位用 Spacer 补齐保证左右对齐。 */
@Composable
private fun KeyGrid(keys: List<String>, cols: Int, onClick: (String) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        keys.chunked(cols).forEach { row ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                row.forEach { k ->
                    Box(
                        Modifier
                            .weight(1f)
                            .height(28.dp)
                            .clip(MaterialTheme.shapes.small)
                            .clickable { onClick(k) },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(k, style = MaterialTheme.typography.labelMedium, maxLines = 1)
                    }
                }
                repeat(cols - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}
