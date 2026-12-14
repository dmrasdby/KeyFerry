package com.keyferry.app.ui.screen

import android.content.ContentValues
import android.net.Uri
import android.provider.MediaStore
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 备份与恢复：备份设置 + 常用文本（不含日志）。
 * 密码留空 = 明文备份；填 6 位以上 = AES-256-GCM 加密。
 * 恢复时按文件头判断是否加密，加密文件在选中后再询问密码。
 * 所有成功与失败都弹 Toast，避免「点了没反应」。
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
    var fileName by remember {
        mutableStateOf("keyferry-backup-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.getDefault()).format(Date()) + ".kfb")
    }
    var urlInput by remember { mutableStateOf(webdavUrl) }
    var userInput by remember { mutableStateOf(webdavUser) }
    var passInput by remember { mutableStateOf(webdavPass) }
    var pendingRestore by remember { mutableStateOf<ByteArray?>(null) }
    var restorePass by remember { mutableStateOf("") }

    fun toast(message: String) {
        Toast.makeText(ctx, message, Toast.LENGTH_LONG).show()
    }

    suspend fun buildBytes(): ByteArray? {
        if (!backupPass.isBlank() && backupPass.length < 6) {
            toast("备份密码至少 6 位；留空则不加密")
            return null
        }
        val result = withContext(Dispatchers.IO) {
            runCatching {
                val json = BackupManager.serialize(
                    settings.snapshot(),
                    container.db.presetDao().observeAll().first(),
                )
                val plain = json.toByteArray(Charsets.UTF_8)
                if (backupPass.isBlank()) plain
                else BackupManager.encrypt(plain, backupPass.toCharArray())
            }
        }
        return result.getOrElse {
            toast("生成备份失败：${it.message}")
            null
        }
    }

    suspend fun writeToDownloads(bytes: ByteArray, name: String): Result<String> = withContext(Dispatchers.IO) {
        var uri: Uri? = null
        var written = false
        try {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, "application/octet-stream")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val target = ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: error("无法创建下载文件")
            uri = target
            ctx.contentResolver.openOutputStream(target)?.use { it.write(bytes) } ?: error("无法写入文件")
            // 系统可能因重名改名，读回实际显示名用于提示
            val actualName = ctx.contentResolver.query(
                target, arrayOf(MediaStore.Downloads.DISPLAY_NAME), null, null, null,
            )?.use { cursor ->
                val idx = cursor.getColumnIndex(MediaStore.Downloads.DISPLAY_NAME)
                if (idx >= 0 && cursor.moveToFirst()) cursor.getString(idx) else null
            } ?: name
            written = true
            Result.success(actualName)
        } catch (t: Throwable) {
            Result.failure(t)
        } finally {
            // 无论成功失败都复位 IS_PENDING；失败时删掉已 insert 的幽灵文件
            uri?.let { u ->
                val done = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
                runCatching { ctx.contentResolver.update(u, done, null, null) }
                if (!written) runCatching { ctx.contentResolver.delete(u, null, null) }
            }
        }
    }

    suspend fun finishRestore(bytes: ByteArray, password: String) {
        val result = withContext(Dispatchers.IO) {
            runCatching {
                val plain = if (BackupManager.isEncrypted(bytes)) {
                    BackupManager.decrypt(bytes, password.toCharArray())
                } else bytes
                val payload = BackupManager.parse(String(plain, Charsets.UTF_8))
                settings.restore(payload.settings)
                container.db.presetDao().replaceAll(payload.presets)
                payload.presets.size
            }
        }
        result.fold(
            onSuccess = { count ->
                restorePass = ""
                toast("恢复成功：$count 条常用文本与设置")
            },
            onFailure = { toast("恢复失败：密码不对或文件损坏（${it.message}）") },
        )
    }

    suspend fun handlePicked(bytes: ByteArray) {
        if (BackupManager.isEncrypted(bytes)) {
            restorePass = ""
            pendingRestore = bytes
        } else {
            finishRestore(bytes, "")
        }
    }

    val openLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) {
            toast("已取消选择备份文件")
            return@rememberLauncherForActivityResult
        }
        scope.launch {
            val bytes = withContext(Dispatchers.IO) {
                runCatching { ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() } }.getOrNull()
            }
            if (bytes == null) toast("读取备份文件失败") else handlePicked(bytes)
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        SectionCard("备份密码（可选）") {
            Text(
                "留空 = 明文备份；填 6 位以上 = AES-256-GCM 加密。备份密码不保存在 App，忘记后加密文件无法恢复。" +
                    "明文备份包含 WiFi / WebDAV 凭据，别放不可信位置。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedTextField(
                value = backupPass,
                onValueChange = { backupPass = it },
                label = { Text("备份密码（可留空）") },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                modifier = Modifier.fillMaxWidth(),
            )
        }

        SectionCard("备份到本地") {
            Text(
                "直接写入系统「下载」目录；文件名在这里修改，不会弹出系统重命名框。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedTextField(
                value = fileName,
                onValueChange = { fileName = it },
                label = { Text("文件名") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            FilledTonalButton(
                onClick = {
                    scope.launch {
                        val bytes = buildBytes() ?: return@launch
                        val name = fileName.ifBlank { "keyferry-backup.kfb" }
                        writeToDownloads(bytes, name).fold(
                            onSuccess = { savedName -> toast("已保存到下载目录：$savedName") },
                            onFailure = { toast("备份失败：${it.message}") },
                        )
                    }
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            ) { Text("备份到下载目录") }
        }

        SectionCard("备份到 WebDAV") {
            Text(
                "填完整文件地址（含文件名），例如 https://dav.example.com/keyferry/backups/latest.kfb。" +
                    "地址、账号和密码保存在本机，并随备份一起导出。" +
                    "http 会明文传输账号密码，建议用 https。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedTextField(value = urlInput, onValueChange = { urlInput = it }, label = { Text("WebDAV URL") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(value = userInput, onValueChange = { userInput = it }, label = { Text("用户名") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(
                value = passInput, onValueChange = { passInput = it }, label = { Text("密码") }, singleLine = true,
                visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth(),
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                FilledTonalButton(
                    onClick = {
                        scope.launch {
                            runCatching {
                                settings.setString("webdav_url", urlInput)
                                settings.setString("webdav_user", userInput)
                                settings.setString("webdav_pass", passInput)
                            }.fold(
                                onSuccess = { toast("WebDAV 设置已保存") },
                                onFailure = { toast("保存 WebDAV 设置失败：${it.message}") },
                            )
                        }
                    },
                    modifier = Modifier.weight(1f).height(52.dp),
                ) { Text("保存设置", maxLines = 1) }
                FilledTonalButton(
                    onClick = {
                        scope.launch {
                            val bytes = buildBytes() ?: return@launch
                            BackupManager.webdavPut(urlInput, userInput, passInput, bytes).fold(
                                onSuccess = { toast("备份成功：已上传到 WebDAV") },
                                onFailure = { toast("备份失败：${it.message}") },
                            )
                        }
                    },
                    modifier = Modifier.weight(1f).height(52.dp),
                ) { Text("开始备份", maxLines = 1) }
            }
        }

        SectionCard("恢复") {
            Text(
                "先选备份文件（网盘即 WebDAV）；若文件已加密，会再让你输入备份密码。恢复会覆盖当前设置和全部常用文本，不能撤销。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(
                    onClick = { openLauncher.launch(arrayOf("*/*")) },
                    modifier = Modifier.weight(1f).height(52.dp),
                ) { Text("本地恢复", maxLines = 1) }
                Button(
                    onClick = {
                        scope.launch {
                            BackupManager.webdavGet(urlInput, userInput, passInput).fold(
                                onSuccess = { handlePicked(it) },
                                onFailure = { toast("下载备份失败：${it.message}") },
                            )
                        }
                    },
                    modifier = Modifier.weight(1f).height(52.dp),
                ) { Text("网盘恢复", maxLines = 1) }
            }
        }
    }

    if (pendingRestore != null) {
        AlertDialog(
            onDismissRequest = { pendingRestore = null },
            title = { Text("此备份已加密") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("输入备份时设置的密码（不是 WebDAV 密码）。", style = MaterialTheme.typography.bodySmall)
                    OutlinedTextField(
                        value = restorePass,
                        onValueChange = { restorePass = it },
                        label = { Text("备份密码") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val bytes = pendingRestore
                    pendingRestore = null
                    if (bytes != null) scope.launch { finishRestore(bytes, restorePass) }
                }) { Text("恢复") }
            },
            dismissButton = { TextButton(onClick = { pendingRestore = null }) { Text("取消") } },
        )
    }
}
