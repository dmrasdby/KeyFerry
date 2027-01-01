package com.keyferry.app.ui.screen

import android.content.ContentValues
import android.net.Uri
import android.provider.MediaStore
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.keyferry.app.AppContainer
import com.keyferry.app.backup.AutoBackup
import com.keyferry.app.backup.BackupManager
import com.keyferry.app.backup.BackupRunner
import com.keyferry.app.backup.BackupSource
import com.keyferry.app.backup.WebDavClient
import com.keyferry.app.backup.WebDavConfig
import com.keyferry.app.backup.WebDavException
import com.keyferry.app.backup.WebDavFile
import com.keyferry.app.data.Settings
import com.keyferry.app.ui.component.PasswordField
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
 * 备份与恢复：设置项 + 常用文本（不含日志）。
 * 备份密码必填（至少 6 位），本机保存，供手动与自动备份共用；备份文件始终 AES-256-GCM 加密。
 * 页面顺序固定：WebDAV → 备份密码 → 恢复 → 备份到本地。
 */
@Composable
fun BackupDetail(scope: CoroutineScope, snackbar: SnackbarHostState) {
    val ctx = LocalContext.current
    val container = remember { AppContainer.get(ctx) }
    val settings = container.settings

    val webdavUrl by settings.webdavUrl.collectAsState(initial = "")
    val webdavUser by settings.webdavUser.collectAsState(initial = "")
    val webdavPass by settings.webdavPass.collectAsState(initial = "")
    val storedBackupPass by settings.backupPass.collectAsState(initial = "")
    val autoMode by settings.autoBackupMode.collectAsState(initial = Settings.DEFAULT_AUTO_MODE)
    val autoLastAt by settings.autoBackupLastAt.collectAsState(initial = 0L)
    val autoLastOk by settings.autoBackupLastOk.collectAsState(initial = false)
    val autoLastMsg by settings.autoBackupLastMsg.collectAsState(initial = "")
    val keepCount by settings.backupKeepCount.collectAsState(initial = Settings.DEFAULT_KEEP_COUNT)

    var backupPass by remember { mutableStateOf("") }
    var urlInput by remember { mutableStateOf("") }
    var userInput by remember { mutableStateOf("") }
    var passInput by remember { mutableStateOf("") }
    var fileName by remember {
        mutableStateOf("keyferry-backup-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.getDefault()).format(Date()) + ".kfb")
    }
    var pendingRestore by remember { mutableStateOf<ByteArray?>(null) }
    var restorePass by remember { mutableStateOf("") }
    var remoteFiles by remember { mutableStateOf<List<WebDavFile>?>(null) }
    var listConfig by remember { mutableStateOf<WebDavConfig?>(null) }
    var busy by remember { mutableStateOf(false) }
    var lastWebDavError by remember { mutableStateOf("") }

    // 存储值异步到达 / 恢复 / 重置后同步回输入框；只在存储值变化时刷新，不打断正在输入的内容。
    LaunchedEffect(webdavUrl, webdavUser, webdavPass) {
        urlInput = webdavUrl
        userInput = webdavUser
        passInput = webdavPass
    }
    LaunchedEffect(storedBackupPass) {
        backupPass = storedBackupPass
    }

    fun toast(message: String) {
        Toast.makeText(ctx, message, Toast.LENGTH_LONG).show()
    }

    fun currentConfig(): WebDavConfig? {
        val normalized = runCatching { WebDavClient.normalizeBaseUrl(urlInput) }.getOrElse {
            toast(it.message ?: "WebDAV 地址格式不正确")
            return null
        }
        return WebDavConfig(normalized.toString(), userInput.trim(), passInput)
    }

    suspend fun persistConfig(config: WebDavConfig) {
        settings.setString("webdav_url", config.baseUrl)
        settings.setString("webdav_user", config.user)
        settings.setString("webdav_pass", config.pass)
    }

    suspend fun buildEncryptedBytes(): ByteArray? {
        if (backupPass.isBlank() || backupPass.length < BackupRunner.MIN_PASSWORD_LENGTH) {
            toast("请先设置备份密码（至少 ${BackupRunner.MIN_PASSWORD_LENGTH} 位）")
            return null
        }
        val result = withContext(Dispatchers.IO) {
            runCatching {
                val presets = container.db.presetDao().observeAll().first()
                val plain = BackupManager.serialize(settings.snapshot(), presets).toByteArray(Charsets.UTF_8)
                BackupManager.encrypt(plain, backupPass.toCharArray())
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
                runCatching { AutoBackup.reschedule(ctx) }
            },
            onFailure = { toast("恢复失败：密码不对或文件损坏（${it.message}）") },
        )
    }

    suspend fun handlePicked(bytes: ByteArray) {
        if (BackupManager.isEncrypted(bytes)) {
            restorePass = storedBackupPass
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

    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())

        // 1. WebDAV（含自动备份与滚动保留份数）
        SectionCard("WebDAV") {
            Text(
                "自动创建 keyferry 文件夹；备份内容为设置与常用文本，不包含日志和本机备份密码。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedTextField(
                value = urlInput,
                onValueChange = { urlInput = it },
                label = { Text("WebDAV 地址（目录）") },
                singleLine = true,
                enabled = !busy,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = userInput,
                onValueChange = { userInput = it },
                label = { Text("用户名") },
                singleLine = true,
                enabled = !busy,
                modifier = Modifier.fillMaxWidth(),
            )
            PasswordField(
                value = passInput,
                onValueChange = { passInput = it },
                label = "密码",
                enabled = !busy,
                canReveal = webdavPass.isBlank(),
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                FilledTonalButton(
                    onClick = {
                        if (busy) return@FilledTonalButton
                        scope.launch {
                            busy = true
                            try {
                                val config = currentConfig() ?: return@launch
                                persistConfig(config)
                                AutoBackup.reschedule(ctx)
                                lastWebDavError = ""
                                toast("WebDAV 设置已保存")
                            } catch (t: Throwable) {
                                lastWebDavError = "保存 WebDAV 设置失败：${t.message}"
                                toast("保存 WebDAV 设置失败：${t.message}")
                            } finally {
                                busy = false
                            }
                        }
                    },
                    enabled = !busy,
                    modifier = Modifier.weight(1f).height(52.dp),
                ) { Text("保存设置", maxLines = 1) }
                Button(
                    onClick = {
                        if (busy) return@Button
                        scope.launch {
                            if (backupPass.isBlank() || backupPass.length < BackupRunner.MIN_PASSWORD_LENGTH) {
                                toast("请先在下方设置备份密码（至少 ${BackupRunner.MIN_PASSWORD_LENGTH} 位）")
                                return@launch
                            }
                            busy = true
                            try {
                                val config = currentConfig() ?: return@launch
                                persistConfig(config)
                                if (backupPass != storedBackupPass) settings.setString("backup_pass", backupPass)
                                val result = BackupRunner.backup(
                                    settings,
                                    container.db,
                                    BackupSource(config, backupPass, keepCount),
                                )
                                lastWebDavError = if (result.ok) "" else result.message
                                toast(result.message)
                                AutoBackup.reschedule(ctx)
                            } catch (t: Throwable) {
                                val msg = if (t is WebDavException) {
                                    t.message ?: "备份失败"
                                } else {
                                    "备份失败：${t.message ?: "未知错误"}"
                                }
                                lastWebDavError = msg
                                toast(msg)
                            } finally {
                                busy = false
                            }
                        }
                    },
                    enabled = !busy,
                    modifier = Modifier.weight(1f).height(52.dp),
                ) { Text("开始备份", maxLines = 1) }
            }

            if (lastWebDavError.isNotBlank()) {
                Text(
                    lastWebDavError,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }

            Text("自动备份", style = MaterialTheme.typography.titleSmall)
            OptionRow(
                options = AutoBackup.MODE_OPTIONS,
                selected = autoMode,
                enabled = !busy,
                label = { autoModeLabel(it) },
                onPick = { mode ->
                    scope.launch {
                        if (mode != AutoBackup.MODE_OFF) {
                            val (_, missing) = BackupRunner.savedSource(settings)
                            if (missing != null) {
                                toast("无法开启自动备份：$missing，请先保存 WebDAV 设置与备份密码")
                                return@launch
                            }
                        }
                        runCatching {
                            settings.setString("auto_backup_mode", mode)
                            AutoBackup.reschedule(ctx)
                        }.fold(
                            onSuccess = {
                                toast(
                                    if (mode == AutoBackup.MODE_OFF) "已关闭自动备份"
                                    else "已开启自动备份：${AutoBackup.labelOf(mode)}",
                                )
                            },
                            onFailure = { toast("保存自动备份设置失败：${it.message}") },
                        )
                    }
                },
            )
            if (autoMode != AutoBackup.MODE_OFF) {
                val status = if (autoLastAt <= 0L) {
                    "尚未执行过自动备份"
                } else {
                    "上次自动备份：${formatBackupTime(autoLastAt)} · ${if (autoLastOk) "成功" else "失败"}" +
                        if (autoLastMsg.isNotBlank()) "\n$autoLastMsg" else ""
                }
                Text(
                    status,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (autoLastAt > 0L && !autoLastOk) MaterialTheme.colorScheme.error
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Text("滚动保留份数", style = MaterialTheme.typography.titleSmall)
            OptionRow(
                options = Settings.KEEP_COUNT_OPTIONS,
                selected = keepCount,
                enabled = !busy,
                label = { "$it 份" },
                onPick = { option ->
                    scope.launch {
                        runCatching { settings.setInt("backup_keep_count", option) }.fold(
                            onSuccess = { toast("滚动保留份数：$option 份") },
                            onFailure = { toast("保存保留份数失败：${it.message}") },
                        )
                    }
                },
            )
        }

        // 2. 备份密码（必填）
        SectionCard("备份密码") {
            Text(
                "至少 ${BackupRunner.MIN_PASSWORD_LENGTH} 位，保存在本机；忘记后无法恢复加密备份。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            PasswordField(
                value = backupPass,
                onValueChange = { backupPass = it },
                label = "备份密码（至少 ${BackupRunner.MIN_PASSWORD_LENGTH} 位）",
                enabled = !busy,
                canReveal = storedBackupPass.isBlank(),
            )
            FilledTonalButton(
                onClick = {
                    if (busy) return@FilledTonalButton
                    scope.launch {
                        if (backupPass.isBlank() || backupPass.length < BackupRunner.MIN_PASSWORD_LENGTH) {
                            toast("备份密码至少 ${BackupRunner.MIN_PASSWORD_LENGTH} 位，不能为空")
                            return@launch
                        }
                        busy = true
                        try {
                            settings.setString("backup_pass", backupPass)
                            AutoBackup.reschedule(ctx)
                            toast("备份密码已保存")
                        } catch (t: Throwable) {
                            toast("保存备份密码失败：${t.message}")
                        } finally {
                            busy = false
                        }
                    }
                },
                enabled = !busy,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            ) { Text("保存备份密码") }
        }

        // 3. 恢复
        SectionCard("恢复") {
            Text(
                "恢复会覆盖当前设置和全部常用文本，不能撤销。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                FilledTonalButton(
                    onClick = { if (!busy) openLauncher.launch(arrayOf("*/*")) },
                    enabled = !busy,
                    modifier = Modifier.weight(1f).height(52.dp),
                ) { Text("本地恢复", maxLines = 1) }
                FilledTonalButton(
                    onClick = {
                        if (busy) return@FilledTonalButton
                        scope.launch {
                            busy = true
                            try {
                                val config = currentConfig() ?: return@launch
                                persistConfig(config)
                                val files = runCatching {
                                    WebDavClient.ensureFolder(config)
                                    WebDavClient.list(config)
                                }.getOrElse {
                                    toast(WebDavClient.describeThrowable(it))
                                    return@launch
                                }
                                if (files.isEmpty()) {
                                    toast("keyferry 文件夹里还没有备份")
                                    return@launch
                                }
                                listConfig = config
                                remoteFiles = WebDavClient.sortNewestFirst(files)
                            } finally {
                                busy = false
                            }
                        }
                    },
                    enabled = !busy,
                    modifier = Modifier.weight(1f).height(52.dp),
                ) { Text("网盘恢复", maxLines = 1) }
            }
        }

        // 4. 备份到本地（最后）
        SectionCard("备份到本地") {
            Text(
                "保存到系统「下载」目录。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedTextField(
                value = fileName,
                onValueChange = { fileName = it },
                label = { Text("文件名") },
                singleLine = true,
                enabled = !busy,
                modifier = Modifier.fillMaxWidth(),
            )
            FilledTonalButton(
                onClick = {
                    if (busy) return@FilledTonalButton
                    scope.launch {
                        busy = true
                        try {
                            val bytes = buildEncryptedBytes() ?: return@launch
                            val name = fileName.ifBlank { "keyferry-backup.kfb" }
                            writeToDownloads(bytes, name).fold(
                                onSuccess = { savedName -> toast("已保存到下载目录：$savedName") },
                                onFailure = { toast("备份失败：${it.message}") },
                            )
                        } finally {
                            busy = false
                        }
                    }
                },
                enabled = !busy,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            ) { Text("备份到下载目录") }
        }
    }

    if (pendingRestore != null) {
        AlertDialog(
            onDismissRequest = { pendingRestore = null },
            title = { Text("此备份已加密") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("输入备份时设置的密码（不是 WebDAV 密码）。", style = MaterialTheme.typography.bodySmall)
                    PasswordField(
                        value = restorePass,
                        onValueChange = { restorePass = it },
                        label = "备份密码",
                        canReveal = storedBackupPass.isBlank(),
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val bytes = pendingRestore
                    pendingRestore = null
                    if (bytes != null) {
                        scope.launch {
                            busy = true
                            try {
                                finishRestore(bytes, restorePass)
                            } finally {
                                busy = false
                            }
                        }
                    }
                }) { Text("恢复") }
            },
            dismissButton = { TextButton(onClick = { pendingRestore = null }) { Text("取消") } },
        )
    }

    val filesForDialog = remoteFiles
    if (filesForDialog != null) {
        AlertDialog(
            onDismissRequest = { remoteFiles = null },
            title = { Text("选择要恢复的备份") },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 360.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    filesForDialog.forEach { file ->
                        val time = WebDavClient.parseTimestamp(file.name)?.let { formatBackupTime(it) }
                            ?: file.lastModified.orEmpty()
                        val shape = RoundedCornerShape(12.dp)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(shape)
                                .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f))
                                .border(
                                    width = 1.dp,
                                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
                                    shape = shape,
                                )
                                .clickable {
                                    remoteFiles = null
                                    val config = listConfig
                                    if (config != null) {
                                        scope.launch {
                                            busy = true
                                            try {
                                                val bytes = runCatching {
                                                    WebDavClient.get(config, file.name)
                                                }.getOrElse {
                                                    toast(WebDavClient.describeThrowable(it))
                                                    return@launch
                                                }
                                                handlePicked(bytes)
                                            } finally {
                                                busy = false
                                            }
                                        }
                                    }
                                }
                                .padding(horizontal = 14.dp, vertical = 11.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = time.ifBlank { "备份文件" },
                                        modifier = Modifier.weight(1f),
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (file.size != null) {
                                        Text(
                                            text = formatFileSize(file.size),
                                            style = MaterialTheme.typography.labelMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                                Text(
                                    text = file.name,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { remoteFiles = null }) { Text("取消") }
            },
        )
    }
}

/** 分段选项：等宽色块，选中用主题容器色，未选中用背景色，不堆叠单选圆点。 */
@Composable
private fun <T> OptionRow(
    options: List<T>,
    selected: T,
    enabled: Boolean,
    label: (T) -> String,
    onPick: (T) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        options.forEach { option ->
            val isSelected = option == selected
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(MaterialTheme.shapes.small)
                    .background(
                        if (isSelected) MaterialTheme.colorScheme.primaryContainer
                        else MaterialTheme.colorScheme.background,
                    )
                    .clickable(enabled = enabled) { onPick(option) }
                    .padding(vertical = 10.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    label(option),
                    style = MaterialTheme.typography.bodySmall.copy(
                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                    ),
                    color = if (isSelected) MaterialTheme.colorScheme.onPrimaryContainer
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
        }
    }
}

private fun autoModeLabel(mode: String): String = when (mode) {
    "off" -> "关闭"
    "4h" -> "4 小时"
    "8h" -> "8 小时"
    "24h" -> "24 小时"
    "48h" -> "48 小时"
    else -> mode
}

private fun formatBackupTime(ms: Long): String =
    SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(ms))

private fun formatFileSize(bytes: Long): String = when {
    bytes >= 1024 * 1024 -> String.format(Locale.US, "%.1f MB", bytes / 1048576.0)
    bytes >= 1024 -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
    else -> "$bytes B"
}
