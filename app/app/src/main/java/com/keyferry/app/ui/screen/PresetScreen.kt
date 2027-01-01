package com.keyferry.app.ui.screen

import androidx.compose.foundation.layout.height
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.fillMaxHeight
import com.keyferry.app.ui.component.SpecialKeyPickerDialog
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.keyferry.app.AppContainer
import com.keyferry.app.data.Preset
import com.keyferry.app.share.ShareSender
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** 常用文本的硬上限，与协议 §5 一致（32 条 × 512 字节）。 */
private const val PRESET_MAX_COUNT = 32
private const val PRESET_MAX_BYTES = 512

/**
 * 常用文本库：接 Room 真实数据。
 *
 * v0.9.3 修复：去掉「示例文本 A/B」假数据；保存真写 content；
 * 「一键发送」真调用发送链路；主次按钮不再颠倒；破坏性操作降为文字按钮。
 * 🔴 Snackbar 不回显常用文本标题（避免标题外泄面）。
 *
 * 2026-12-10 重排（用户反馈「布局乱」）：
 * - 一屏只做一件事：列表页（搜索 + 分组列表 + 新建入口）/ 编辑页（标题 + 正文）
 *   分成两级，不再「上面列表、下面永远挂着一张新增表单」抢空间
 * - 卡片里分三层：标题（一行截断）→ 正文预览（两行截断）→ 元信息 + 操作
 * - 删除加二次确认；删除按钮用错误色、放在最右，和「发送」拉开距离
 * - 空列表 / 搜不到 是两种不同状态，文案分开写
 */
@Composable
fun PresetScreen(snackbar: SnackbarHostState, scope: CoroutineScope) {
    val context = LocalContext.current
    val container = remember { AppContainer.get(context) }
    val dao = remember { container.db.presetDao() }
    val localScope = rememberCoroutineScope()

    // 🔴 observeAll() 每次调用都新建一个 Flow（Room 内部 createFlow），
    //    直接写在组合里的话每次重组都会重新订阅 + 重新查库。
    //    和首页同一个坑，2026-12-11 一并修。
    val allFlow = remember(dao) { dao.observeAll() }
    val all by allFlow.collectAsState(initial = emptyList())

    var query by remember { mutableStateOf("") }
    // editorOpen 和 editingId 分开：新建时 id 还是空的，不能拿 id 判断「有没有开编辑页」
    var editorOpen by remember { mutableStateOf(false) }
    var editingId by remember { mutableStateOf<Int?>(null) }
    var pendingDelete by remember { mutableStateOf<Preset?>(null) }

    // 编辑页按系统返回回到列表，而不是退出 App
    BackHandler(enabled = editorOpen) { editorOpen = false }

    val shown = remember(all, query) {
        if (query.isBlank()) all
        else all.filter {
            it.title.contains(query, ignoreCase = true) ||
                it.content.contains(query, ignoreCase = true)
        }
    }

    if (editorOpen) {
        PresetEditor(
            initial = editingId?.let { id -> all.firstOrNull { it.id == id } },
            onCancel = { editorOpen = false },
            onSave = { newTitle, newBody ->
                localScope.launch {
                    val bytes = newBody.toByteArray(Charsets.UTF_8)
                    val editing = editingId?.let { id -> all.firstOrNull { it.id == id } }
                    when {
                        newTitle.isBlank() -> snackbar.showSnackbar("标题不能为空")
                        newBody.isBlank() -> snackbar.showSnackbar("正文不能为空")
                        bytes.size > PRESET_MAX_BYTES ->
                            snackbar.showSnackbar("正文 ${bytes.size} 字节，超过 $PRESET_MAX_BYTES 字节上限")
                        editing == null && all.size >= PRESET_MAX_COUNT ->
                            snackbar.showSnackbar("已达 $PRESET_MAX_COUNT 条上限，先删一条再新增")
                        else -> {
                            dao.upsert(
                                editing?.copy(
                                    title = newTitle.trim(),
                                    content = newBody,
                                    updatedAt = System.currentTimeMillis(),
                                ) ?: Preset(
                                    id = (all.maxOfOrNull { it.id } ?: 0) + 1,
                                    title = newTitle.trim(),
                                    content = newBody,
                                )
                            )
                            editorOpen = false
                            snackbar.showSnackbar(if (editing == null) "已保存" else "已更新")
                        }
                    }
                }
            },
        )
        return
    }

    Column(
        Modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("常用文本", style = MaterialTheme.typography.headlineSmall)
                Text(
                    "${all.size} / $PRESET_MAX_COUNT 条 · 每条 ≤ $PRESET_MAX_BYTES 字节",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            FilledTonalButton(
                onClick = {
                    editingId = null
                    editorOpen = true
                },
                enabled = all.size < PRESET_MAX_COUNT,
            ) { Text("新建") }
        }

        // 只有真有几条时才值得给搜索框；空列表时搜索是纯噪音
        if (all.isNotEmpty()) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                label = { Text("搜索标题或正文") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        when {
            all.isEmpty() -> EmptyPresetGuide(onCreate = {
                editingId = null
                editorOpen = true
            })
            shown.isEmpty() -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "没有匹配「$query」的常用文本。",
                    style = MaterialTheme.typography.bodyMedium,
                )
                TextButton(onClick = { query = "" }) { Text("清除搜索") }
            }
            else -> PresetList(
                presets = shown,
                onSend = { preset ->
                    localScope.launch {
                        val r = ShareSender.send(context, preset.content)
                        snackbar.showSnackbar(
                            when (r) {
                                is ShareSender.Outcome.Sent -> "已发送 #${r.seq}"
                                is ShareSender.Outcome.Rejected -> "已拒绝：${r.reason}"
                                is ShareSender.Outcome.Failed -> "发送失败：${r.reason}"
                            }
                        )
                    }
                },
                onEdit = { preset ->
                    editingId = preset.id
                    editorOpen = true
                },
                onDelete = { preset -> pendingDelete = preset },
                modifier = Modifier.weight(1f),
            )
        }
    }

    pendingDelete?.let { preset ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("删除这条常用文本？") },
            text = {
                Text("「${preset.title}」会从本机删除，删了找不回来。设备上已同步的宏不受影响。")
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val id = preset.id
                        pendingDelete = null
                        localScope.launch {
                            dao.delete(id)
                            snackbar.showSnackbar("已删除")
                        }
                    },
                    colors = ButtonDefaults.textButtonColors(
                        contentColor = MaterialTheme.colorScheme.error,
                    ),
                ) { Text("删除") }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) { Text("取消") }
            },
        )
    }
}

/** 列表本体：按 group 分组，组名不同才显示组标题（只有「默认」时标题是噪音）。 */
@Composable
private fun PresetList(
    presets: List<Preset>,
    onSend: (Preset) -> Unit,
    onEdit: (Preset) -> Unit,
    onDelete: (Preset) -> Unit,
    modifier: Modifier = Modifier,
) {
    val groups = remember(presets) {
        presets.groupBy { it.group.ifBlank { "默认" } }
    }
    LazyColumn(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        groups.forEach { (name, items) ->
            if (groups.size > 1) {
                item(key = "header_$name") {
                    Text(
                        "$name · ${items.size} 条",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
            }
            items(items, key = { it.id }) { preset ->
                PresetCard(
                    preset = preset,
                    onSend = { onSend(preset) },
                    onEdit = { onEdit(preset) },
                    onDelete = { onDelete(preset) },
                )
            }
        }
    }
}

/**
 * 一条常用文本：标题 → 正文预览 → 元信息 + 操作，三层从上到下。
 *
 * 预览把换行折成空格再截两行：整段铺开会让一屏只剩一两条，
 * 折行后又能看出「这段大概是什么」，两者取中间。
 */
@Composable
private fun PresetCard(
    preset: Preset,
    onSend: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    val preview = remember(preset.content) {
        preset.content.trim().replace(Regex("\\s+"), " ").take(240)
    }
    val bytes = remember(preset.content) { preset.content.toByteArray(Charsets.UTF_8).size }

    Card(
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            Modifier.padding(start = 14.dp, end = 8.dp, top = 12.dp, bottom = 4.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    preset.title,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (preset.pinned) {
                    Text(
                        "置顶",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(start = 8.dp),
                    )
                }
            }
            Text(
                preview,
                style = MaterialTheme.typography.bodySmall,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            // 元信息单独一行：和三个按钮挤在同一行时，窄屏上「N 字符 · N 字节」会被
            // 挤成省略号，反而看不出内容长度。
            Text(
                "${preset.content.length} 字符 · $bytes 字节",
                style = MaterialTheme.typography.labelSmall,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.End,
            ) {
                TextButton(onClick = onEdit) { Text("编辑") }
                TextButton(
                    onClick = onDelete,
                    colors = ButtonDefaults.textButtonColors(
                        contentColor = MaterialTheme.colorScheme.error,
                    ),
                ) { Text("删除") }
                FilledTonalButton(onClick = onSend) { Text("发送") }
            }
        }
    }
}

/** 空状态：先讲清「常用文本是干什么的」，再给一个能直接点的入口。 */
@Composable
private fun EmptyPresetGuide(onCreate: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("还没有常用文本", style = MaterialTheme.typography.titleMedium)
        Text(
            "常用文本是「一句话就发」的模板：把常发的内容（地址、口令、固定回复）存一条，" +
                "之后在「搬运」页点一下就能填进输入框，不用每次重新打。",
            style = MaterialTheme.typography.bodyMedium,
        )
        Text(
            "添加方法：点右上角「新建」→ 填标题和正文 → 保存。标题只用来分辨，" +
                "正文才是真正发出去的内容。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Button(onClick = onCreate, modifier = Modifier.heightIn(min = 48.dp)) {
            Text("添加第一条")
        }
    }
}

/** 编辑页：只做「标题 + 正文」两件事，保存前把上限算给用户看。 */
@Composable
private fun PresetEditor(
    initial: Preset?,
    onCancel: () -> Unit,
    onSave: (title: String, body: String) -> Unit,
) {
    // key(initial?.id) 由调用方保证：每次进编辑页都是新组合（if 分支切换）
    var title by remember { mutableStateOf(initial?.title.orEmpty()) }
    var body by remember { mutableStateOf(TextFieldValue(initial?.content.orEmpty())) }
    var showPicker by remember { mutableStateOf(false) }
    val bytes = body.text.toByteArray(Charsets.UTF_8).size
    val overLimit = bytes > PRESET_MAX_BYTES

    Column(
        Modifier.fillMaxSize()
            .padding(horizontal = 20.dp, vertical = 12.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onCancel) { Icon(Icons.Filled.ArrowBack, "返回常用文本") }
            Text(
                if (initial == null) "新建常用文本" else "编辑常用文本",
                style = MaterialTheme.typography.headlineSmall,
            )
        }

        OutlinedTextField(
            value = title,
            onValueChange = { title = it },
            label = { Text("标题") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )

        // 多行大框不用 label（空 label 会垂直居中在框里），标题放框上方
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("正文（真正发出去的内容）", style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
            TextButton(onClick = { showPicker = true }) { Text("添加特殊按键") }
        }
        OutlinedTextField(
            value = body,
            onValueChange = { body = it },
            placeholder = { Text("要发出去的内容…") },
            supportingText = {
                Text(
                    if (overLimit) "已超 ${bytes - PRESET_MAX_BYTES} 字节，保存会被拒绝"
                    else "$bytes / $PRESET_MAX_BYTES 字节（中文 1 字约 3 字节）"
                )
            },
            isError = overLimit,
            minLines = 6,
            modifier = Modifier.fillMaxWidth().heightIn(min = 180.dp, max = 360.dp),
        )

        if (showPicker) {
            SpecialKeyPickerDialog(
                onDismiss = { showPicker = false },
                onInsert = { name ->
                    val ns = body.text + "{" + name + "}"
                    body = TextFieldValue(ns, TextRange(ns.length))
                    showPicker = false
                },
            )
        }

        // 🔴 按钮行用固定高度 + 不参与纵向压缩（键盘弹起时可视区变矮，
        //    原来 weight(1f) 的按钮会被压扁变形）。整页加 verticalScroll 由外层负责。
        Row(
            Modifier.fillMaxWidth().height(52.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Button(
                onClick = { onSave(title, body.text) },
                enabled = title.isNotBlank() && body.text.isNotBlank() && !overLimit,
                modifier = Modifier.weight(1f).fillMaxHeight(),
            ) { Text("保存") }
            TextButton(
                onClick = onCancel,
                modifier = Modifier.fillMaxHeight(),
            ) { Text("取消") }
        }

        Text(
            "标题只用于本机分辨，不会发出去；正文超过 $PRESET_MAX_BYTES 字节存不进设备（协议 §5）。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
