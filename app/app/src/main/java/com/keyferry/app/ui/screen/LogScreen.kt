package com.keyferry.app.ui.screen

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.keyferry.app.AppContainer
import com.keyferry.app.data.LogEntry
import com.keyferry.app.log.LogExporter
import com.keyferry.app.ui.component.SectionCard
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * 日志（诊断页内部）：**一块卡片**——顶部说明、中间最近日志、底部导出/清空，属于同一功能，不拆两段。
 *
 * 🔴 日志永不记录正文、无正文开关；本页刻意不提供任何关闭记录或记录正文的控件。
 */
@Composable
fun LogDetail(snackbar: SnackbarHostState, scope: CoroutineScope) {
    val ctx = LocalContext.current
    val container = remember { AppContainer.get(ctx) }
    val localScope = rememberCoroutineScope()
    var records by remember { mutableStateOf<List<LogEntry>>(emptyList()) }
    var confirmClear by remember { mutableStateOf(false) }
    val refresh: suspend () -> Unit = {
        records = runCatching { container.db.logDao().recent(100) }.getOrDefault(emptyList())
    }

    LaunchedEffect(Unit) { refresh() }

    // SAF：用户自己选保存位置，App 不写共享存储
    var pendingJsonl by remember { mutableStateOf<String?>(null) }
    val saveLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        val jsonl = pendingJsonl
        if (uri != null && jsonl != null) {
            runCatching {
                ctx.contentResolver.openOutputStream(uri)?.use { it.write(jsonl.toByteArray()) }
            }
            localScope.launch { snackbar.showSnackbar("已导出 ${records.size} 条日志") }
        }
        pendingJsonl = null
    }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        SectionCard("排查日志") {
            Text(
                "只记元数据：时间、级别、事件码、链路、序号、长度、耗时与数字参数；不含任何正文。" +
                    "日志始终开启，最近 100 条，仅提供查看、导出与清空。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            // 记录列表
            Column(
                Modifier.fillMaxWidth().heightIn(max = 320.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (records.isEmpty()) {
                    Text("暂无日志。发送或连接动作后会在此显示元数据。",
                        style = MaterialTheme.typography.bodySmall)
                } else {
                    records.forEach { r ->
                        Text(
                            "${r.ts}  ${r.lv}  code=${r.code}  link=${r.link}  seq=${r.seq}  len=${r.len}",
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(vertical = 2.dp),
                        )
                    }
                }
            }

            // 导出 / 清空（与记录同属"排查日志"，放在同一卡片底部）
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                FilledTonalButton(
                    onClick = {
                        pendingJsonl = LogExporter.toJsonl(records)
                        saveLauncher.launch("keyferry-log.jsonl")
                    },
                    modifier = Modifier.weight(1f),
                ) { Text("导出") }
                Button(
                    onClick = { confirmClear = true },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                    ),
                    modifier = Modifier.weight(1f),
                ) { Text("清空") }
            }
        }
    }

    // 清空不可撤销，点一下就没 —— 二次确认，避免手滑
    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("确认清空日志？") },
            text = {
                Text("本机最近 100 条日志会被删掉，清空后只剩一条「日志清空」记录，无法撤销。")
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmClear = false
                        localScope.launch {
                            container.logger.clear()
                            refresh.invoke()
                            snackbar.showSnackbar("已清空，并留下一条清空记录")
                        }
                    },
                    colors = ButtonDefaults.textButtonColors(
                        contentColor = MaterialTheme.colorScheme.error,
                    ),
                ) { Text("清空") }
            },
            dismissButton = {
                TextButton(onClick = { confirmClear = false }) { Text("取消") }
            },
        )
    }
}
