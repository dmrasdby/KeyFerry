package com.keyferry.app.ui.screen

import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.keyferry.app.AppContainer
import com.keyferry.app.backup.BackupManager
import com.keyferry.app.ui.component.SectionCard
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * 备份与恢复：设置 + 常用文本，AES-GCM 加密成单个文件。
 * 备份密码不落盘；WebDAV 地址/账号/密码按用户选择保存在设置里，并随加密备份一起导出。
 */
@Composable
fun BackupDetail(scope: CoroutineScope, snackbar: SnackbarHostState) {
    val ctx = LocalContext.current
    val container = remember { AppContainer.get(ctx) }
    val settings = container.settings
    val webdavUrl by settings.webdavUrl.collectAsState(initial = "")
    val webdavUser by settings.webdavUser.collectAsState(initial = "")
    val webdavPass by settings.webdavPass.collectAsState(initial = "")

    var backupPass by remember { mutableStateOf("") }
    var urlInput by remember { mutableStateOf(webdavUrl) }
    var userInput by remember { mutableStateOf(webdavUser) }
    var passInput by remember { mutableStateOf(webdavPass) }
    var pendingBytes by remember { mutableStateOf<ByteArray?>(null) }

    suspend fun say(text: String) { snackbar.showSnackbar(text) }

    suspend fun makeBackup(): ByteArray? {
        if (backupPass.length < 6) { say("备份密码至少 6 位"); return null }
        return runCatching {
            val snapshot = settings.snapshot()
            val presets = container.db.presetDao().observeAll().first()
            val json = BackupManager.serialize(snapshot, presets)
            BackupManager.encrypt(json.toByteArray(Charsets.UTF_8), backupPass.toCharArray())
        }.onFailure { say("备份生成失败：${it.message}") }.getOrNull()
    }

    suspend fun applyBackup(bytes: ByteArray) {
        if (backupPass.length < 6) { say("请先填备份密码（至少 6 位）"); return }
        runCatching {
            val plain = BackupManager.decrypt(bytes, backupPass.toCharArray())
            val payload = BackupManager.parse(String(plain, Charsets.UTF_8))
            settings.restore(payload.settings)
            container.db.presetDao().clear()
            payload.presets.forEach { container.db.presetDao().upsert(it) }
            say("已恢复 ${payload.presets.size} 条常用文本与设置")
        }.onFailure { say("恢复失败：${it.message}") }
    }

    val saveLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        val bytes = pendingBytes
        if (uri != null && bytes != null) {
            runCatching { ctx.contentResolver.openOutputStream(uri)?.use { it.write(bytes) } }
                .onSuccess { scope.launch { say("已保存到本地") } }
                .onFailure { scope.launch { say("保存失败：${it.message}") } }
        }
        pendingBytes = null
    }
    val openLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            val bytes = runCatching { ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() } }.getOrNull()
            if (bytes != null) scope.launch { applyBackup(bytes) } else scope.launch { say("读取文件失败") }
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        SectionCard("备份密码") {
            Text(
                "备份文件用这个密码加密，App 不保存它；忘记就无法恢复。至少 6 位。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedTextField(
                value = backupPass,
                onValueChange = { backupPass = it },
                label = { Text("备份密码") },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                modifier = Modifier.fillMaxWidth(),
            )
        }

        SectionCard("WebDAV 设置") {
            Text(
                "填完整文件地址（含文件名），例如 https://dav.example.com/keyferry/backups/latest.kfb。" +
                    "地址、账号和密码会保存在本机，并随加密备份一起导出。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedTextField(value = urlInput, onValueChange = { urlInput = it }, label = { Text("WebDAV URL") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(value = userInput, onValueChange = { userInput = it }, label = { Text("用户名") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(
                value = passInput, onValueChange = { passInput = it }, label = { Text("密码") }, singleLine = true,
                visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth(),
            )
            FilledTonalButton(
                onClick = {
                    scope.launch {
                        runCatching {
                            settings.setString("webdav_url", urlInput)
                            settings.setString("webdav_user", userInput)
                            settings.setString("webdav_pass", passInput)
                        }.onSuccess { say("WebDAV 设置已保存") }.onFailure { say("保存失败：${it.message}") }
                    }
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            ) { Text("保存 WebDAV 设置") }
        }

        SectionCard("备份") {
            Text(
                "备份包含全部设置（含 WiFi 与 WebDAV 凭据）和常用文本，不含日志。文件已加密，请妥善保管。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                FilledTonalButton(
                    onClick = {
                        scope.launch {
                            val bytes = makeBackup()
                            if (bytes != null) {
                                pendingBytes = bytes
                                saveLauncher.launch("keyferry-backup-${System.currentTimeMillis()}.kfb")
                            }
                        }
                    },
                    modifier = Modifier.weight(1f),
                ) { Text("备份到本地") }
                FilledTonalButton(
                    onClick = {
                        scope.launch {
                            val bytes = makeBackup()
                            if (bytes != null) {
                                val r = BackupManager.webdavPut(urlInput, userInput, passInput, bytes)
                                say(r.fold({ "已上传到 WebDAV" }, { "上传失败：${it.message}" }))
                            }
                        }
                    },
                    modifier = Modifier.weight(1f),
                ) { Text("备份到 WebDAV") }
            }
        }

        SectionCard("恢复") {
            Text(
                "恢复会覆盖当前设置和全部常用文本，且不能撤销；请先做一次备份。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(
                    onClick = { openLauncher.launch(arrayOf("*/*")) },
                    modifier = Modifier.weight(1f),
                ) { Text("从本地恢复") }
                Button(
                    onClick = {
                        scope.launch {
                            val r = BackupManager.webdavGet(urlInput, userInput, passInput)
                            r.fold(
                                onSuccess = { applyBackup(it) },
                                onFailure = { say("下载失败：${it.message}") },
                            )
                        }
                    },
                    modifier = Modifier.weight(1f),
                ) { Text("从 WebDAV 恢复") }
            }
            Spacer(Modifier.padding(top = 2.dp))
        }
    }
}
