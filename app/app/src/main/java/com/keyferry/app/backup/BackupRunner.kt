package com.keyferry.app.backup

import com.keyferry.app.data.KeyFerryDatabase
import com.keyferry.app.data.Settings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** 一次备份实际使用的配置（手动用页面已保存草稿，自动用 DataStore 已保存值）。 */
data class BackupSource(
    val webdav: WebDavConfig,
    val backupPass: String,
    val keepCount: Int,
)

/** 备份结果：message 可直接展示给用户。 */
data class BackupResult(
    val ok: Boolean,
    val message: String,
    val fileName: String? = null,
)

/**
 * 手动/自动备份共用入口：生成 JSON → AES 加密 → 创建 keyferry 目录 → PUT → 按份数滚动清理。
 * 全局互斥，避免手动与自动同时写同名文件或删除竞态。
 */
object BackupRunner {

    const val MIN_PASSWORD_LENGTH = 6

    private val mutex = Mutex()

    /** 读取已保存的 WebDAV / 备份密码 / 保留份数；不完整时返回 (null, 原因)。 */
    suspend fun savedSource(settings: Settings): Pair<BackupSource?, String?> {
        val baseUrl = settings.webdavUrl.first()
        val user = settings.webdavUser.first()
        val pass = settings.webdavPass.first()
        val backupPass = settings.backupPass.first()
        val keepCount = settings.backupKeepCount.first()
        if (baseUrl.isBlank()) return null to "未填写 WebDAV 地址"
        if (backupPass.isBlank() || backupPass.length < MIN_PASSWORD_LENGTH) {
            return null to "未设置备份密码（至少 $MIN_PASSWORD_LENGTH 位）"
        }
        val validUrl = runCatching { WebDavClient.normalizeBaseUrl(baseUrl) }
        if (validUrl.isFailure) {
            return null to (validUrl.exceptionOrNull()?.message ?: "WebDAV 地址无效")
        }
        return BackupSource(WebDavConfig(baseUrl, user, pass), backupPass, keepCount) to null
    }

    suspend fun backup(
        settings: Settings,
        db: KeyFerryDatabase,
        source: BackupSource,
    ): BackupResult {
        if (source.backupPass.isBlank() || source.backupPass.length < MIN_PASSWORD_LENGTH) {
            return BackupResult(false, "未设置备份密码（至少 $MIN_PASSWORD_LENGTH 位）")
        }
        return mutex.withLock {
        withContext(Dispatchers.IO) {
            val fileName = WebDavClient.newBackupFileName()
            try {
                val presets = db.presetDao().observeAll().first()
                val plain = BackupManager.serialize(settings.snapshot(), presets).toByteArray(Charsets.UTF_8)
                val bytes = BackupManager.encrypt(plain, source.backupPass.toCharArray())
                WebDavClient.ensureFolder(source.webdav)
                WebDavClient.put(source.webdav, fileName, bytes)
                pruneOldBackups(source.webdav, fileName, source.keepCount)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                val message = if (t is WebDavException) {
                    t.message ?: "备份失败"
                } else {
                    "备份失败：${WebDavClient.describeThrowable(t)}"
                }
                BackupResult(false, message)
            }
        }
        }
    }

    /**
     * 滚动清理：上传成功后列出远端备份，超过 keepCount 的从最旧开始删。
     * 清理失败（列目录或删单个文件）不算备份失败，只在结果里附警告。
     */
    private suspend fun pruneOldBackups(
        config: WebDavConfig,
        uploadedFileName: String,
        keepCount: Int,
    ): BackupResult {
        val listed = runCatching { WebDavClient.list(config) }
        if (listed.isFailure) {
            val reason = WebDavClient.describeThrowable(listed.exceptionOrNull()!!)
            return BackupResult(true, "备份成功：$uploadedFileName（旧备份未清理：$reason）", uploadedFileName)
        }
        val files = listed.getOrDefault(emptyList()) + WebDavFile(uploadedFileName)
        val expired = WebDavClient.expiredFiles(files, keepCount)
        var deleted = 0
        var failed = 0
        for (file in expired) {
            if (file.name == uploadedFileName) continue
            val result = runCatching { WebDavClient.delete(config, file.name) }
            if (result.isSuccess) deleted++ else failed++
        }
        val parts = mutableListOf("备份成功：$uploadedFileName")
        if (deleted > 0) parts += "已清理 $deleted 个旧备份"
        if (failed > 0) parts += "$failed 个旧备份删除失败"
        return BackupResult(true, parts.joinToString("；"), uploadedFileName)
    }
}
