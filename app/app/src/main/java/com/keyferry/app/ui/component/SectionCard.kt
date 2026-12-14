package com.keyferry.app.ui.component

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp

/** 设置分组容器：大圆角卡片配中文标题，内部逐项由调用方填充。 */
@Composable
fun SectionCard(
    title: String,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Card(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        ),
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            content()
        }
    }
}

/**
 * 单选项行：整行可点，选中态由单选圆点表达，带语义描述。
 *
 * [desc] 写「改了会怎样」而不是复述名字 —— 设置页最容易犯的错是只有名字，
 * 用户不敢动、也不知道动了有什么后果。
 * [optionLabel] 把 A/B、P1/P2 这类内部代号翻译成人话，代号本身留在描述里解释。
 */
@Composable
fun ChoiceRow(
    label: String,
    options: List<String>,
    selected: String,
    desc: String? = null,
    optionLabel: (String) -> String = { it },
    onPick: (String) -> Unit,
) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        if (label.isNotBlank()) Text(label, style = MaterialTheme.typography.bodyLarge)
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            options.forEach { option ->
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 40.dp)
                        .clickable { onPick(option) }
                        .semantics { contentDescription = "$label：${optionLabel(option)}" },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(selected = option == selected, onClick = null)
                    Text(optionLabel(option), style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
        if (desc != null) {
            Text(
                desc,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * 数值设置行：带单位说明，仅接受数字键盘。
 *
 * 🔴 数值输入采用「本地草稿 + 确认按钮」：
 *
 * 若把 `onValueChange` 直接接到外部的 onChange（每次按键都写盘），
 * 会带来三个问题：
 *   1. **无法清空重输**：想从 32 改成 0，删到只剩空串时 onChange("") 立刻
 *      被调用，上层 `toIntOrNull()` 得到 null → 不保存，但输入框的 value
 *      来自已保存的值（32），于是又跳回 32，永远删不干净。
 *      用户只能「先删到 3 再补 0」这种别扭操作。
 *   2. **无确认按钮**：每敲一个数字就写一次 NVS + 一次 BLE setConfig，
 *      改 255 会发 3 次请求，中途断连就留下半截值。
 *   3. **没有范围校验**：可以输入 99999，设备端才夹住，用户不知道。
 *
 * 实现要求：
 *   - 输入框只改本地 state，不碰存储
 *   - 失去焦点或点确认时才提交
 *   - 非法值（空 / 非数字 / 超范围）就地提示，不提交
 *
 * [min]/[max] 是设备端真实范围，必须由调用方按契约填，不要写死 0-255 ——
 * 不同配置项的范围不一样（key_delay 是 0-2000，led 是 0-255）。
 */
@Composable
fun NumberRow(
    label: String,
    value: String,
    unit: String,
    desc: String? = null,
    min: Int = 0,
    max: Int = Int.MAX_VALUE,
    onChange: (String) -> Unit,
) {
    // 本地草稿：初始等于已保存值。外部值变化时（比如重置设置）同步回来，
    // 但用户正在编辑时不覆盖，否则会把输入打断。
    var draft by remember(value) { mutableStateOf(value) }
    var focused by remember { mutableStateOf(false) }

    val parsed = draft.trim().toIntOrNull()
    val invalid = draft.isNotBlank() && (parsed == null || parsed < min || parsed > max)
    val canCommit = parsed != null && parsed in min..max && draft != value

    fun commit() {
        val v = draft.trim().toIntOrNull() ?: return
        if (v in min..max) onChange(v.toString())
    }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().heightIn(min = 40.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "$label（$unit）",
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.weight(1f),
            )
            OutlinedTextField(
                value = draft,
                onValueChange = { draft = it },
                singleLine = true,
                isError = invalid,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier
                    .width(80.dp)
                    .semantics { contentDescription = "$label 输入框" }
                    .onFocusChanged { st ->
                        // 失焦时自动提交 —— 用户点别处就当作确认，
                        // 不必每次都回来点按钮（手机上少一次点击）。
                        if (focused && !st.isFocused) commit()
                        focused = st.isFocused
                    },
            )
        }

        if (invalid) {
            Text(
                "请输入 $min–$max 之间的整数",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }

        // 确认按钮只在「有未提交的合法改动」时出现，平时不占空间也不碍眼。
        if (canCommit) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = { commit() }) { Text("应用") }
            }
        }

        if (desc != null) {
            Text(
                desc,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}


/**
 * 盘符选择行：输入一个英文字母（A–Z），而不是数字。
 *
 * 底层存储仍是 1..26 的整数（固件 `profile_drive` 就是整数），
 * 这里只负责字母和数字之间的换算 —— 用户不该看到「A=1, E=5」这种对照表。
 *
 * 交互与 [NumberRow] 一致：本地草稿 + 失焦自动提交 + 非法值就地提示，
 * 避免每敲一个字符就写一次盘。
 */
@Composable
fun LetterRow(
    label: String,
    value: String,
    desc: String? = null,
    onChange: (String) -> Unit,
) {
    var draft by remember(value) { mutableStateOf(value) }
    var focused by remember { mutableStateOf(false) }

    val cleaned = draft.trim().uppercase()
    val invalid = cleaned.isNotEmpty() && (cleaned.length != 1 || cleaned[0] !in 'A'..'Z')
    val canCommit = cleaned.length == 1 && cleaned[0] in 'A'..'Z' && cleaned != value

    fun commit() {
        val v = draft.trim().uppercase()
        if (v.length == 1 && v[0] in 'A'..'Z') onChange(v)
    }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().heightIn(min = 40.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                label,
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.weight(1f),
            )
            OutlinedTextField(
                value = draft,
                // 只保留第一个字母，并转大写 —— 用户不用管大小写
                onValueChange = { draft = it.take(1).uppercase() },
                singleLine = true,
                isError = invalid,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text),
                modifier = Modifier
                    .width(80.dp)
                    .semantics { contentDescription = "$label 输入框" }
                    .onFocusChanged { st ->
                        if (focused && !st.isFocused) commit()
                        focused = st.isFocused
                    },
            )
        }

        if (invalid) {
            Text(
                "请输入单个英文字母 A–Z",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }

        if (canCommit) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = { commit() }) { Text("应用") }
            }
        }

        if (desc != null) {
            Text(
                desc,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
