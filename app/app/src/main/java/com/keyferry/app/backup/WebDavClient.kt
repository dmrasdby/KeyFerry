package com.keyferry.app.backup

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** WebDAV 连接配置：地址是「文件夹地址」，keyferry 目录由 App 自动创建。 */
data class WebDavConfig(val baseUrl: String, val user: String, val pass: String)

/** 网盘 keyferry 目录里的一个备份文件。 */
data class WebDavFile(
    val name: String,
    val size: Long? = null,
    val lastModified: String? = null,
)

/** 统一的 WebDAV 失败：message 已是可直接展示给用户的中文原因。 */
class WebDavException(message: String) : Exception(message)

/**
 * WebDAV 目录化客户端。
 *
 * 目录约定：用户在页面填 WebDAV 根地址或某个目录地址，App 在其下固定使用 keyferry/ 文件夹。
 * 备份文件名固定 keyferry-backup-yyyyMMdd-HHmmss.kfb，滚动保留由 [expiredFiles] 决定。
 *
 * 安全约定：不打印、不记录密码与凭据；抛出的错误信息也不包含密码。
 */
object WebDavClient {

    const val FOLDER = "keyferry"
    const val FILE_PREFIX = "keyferry-backup-"
    const val FILE_SUFFIX = ".kfb"

    private const val NAME_PATTERN = "yyyyMMdd-HHmmss"
    private const val PROPFIND_BODY =
        """<?xml version="1.0" encoding="utf-8"?><d:propfind xmlns:d="DAV:"><d:prop><d:displayname/><d:getcontentlength/><d:getlastmodified/><d:resourcetype/></d:prop></d:propfind>"""

    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .callTimeout(25, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    // ---------------------------------------------------------------- 纯逻辑（可单测）

    /**
     * 规范化用户填入的 WebDAV 地址：去空格、缺协议补 https、只留 http/https。
     * 旧版保存的「完整文件地址」（以 .kfb 结尾）会忽略文件名只保留父目录。
     */
    fun normalizeBaseUrl(raw: String): HttpUrl {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) throw WebDavException("请先填写 WebDAV 地址")
        val withScheme = if (trimmed.contains("://")) trimmed else "https://$trimmed"
        val parsed = withScheme.toHttpUrlOrNull()
            ?: throw WebDavException("WebDAV 地址格式不正确：请填 http:// 或 https:// 开头的完整地址")
        return parsed
    }

    /** 计算固定备份目录地址：<地址>/keyferry/；若地址本身已以 keyferry 结尾则不重复拼接。 */
    fun folderUrl(rawBase: String): HttpUrl {
        val base = normalizeBaseUrl(rawBase)
        val segments = base.pathSegments.filter { it.isNotEmpty() }.toMutableList()
        if (segments.isNotEmpty() && segments.last().endsWith(FILE_SUFFIX, ignoreCase = true)) {
            segments.removeAt(segments.lastIndex)
        }
        if (segments.lastOrNull() != FOLDER) segments.add(FOLDER)
        val builder = base.newBuilder().query(null).fragment(null).encodedPath("/")
        for (segment in segments) builder.addPathSegment(segment)
        builder.addPathSegment("")
        return builder.build()
    }

    fun fileUrl(folderUrl: HttpUrl, fileName: String): HttpUrl =
        folderUrl.newBuilder().addPathSegment(fileName).build()

    fun newBackupFileName(
        nowMs: Long = System.currentTimeMillis(),
        timeZone: TimeZone = TimeZone.getDefault(),
    ): String {
        val format = SimpleDateFormat(NAME_PATTERN, Locale.US)
        format.timeZone = timeZone
        return FILE_PREFIX + format.format(Date(nowMs)) + FILE_SUFFIX
    }

    fun isManagedFileName(name: String): Boolean =
        name.startsWith(FILE_PREFIX) && name.endsWith(FILE_SUFFIX) && name.length > FILE_PREFIX.length + FILE_SUFFIX.length

    fun parseTimestamp(
        name: String,
        timeZone: TimeZone = TimeZone.getDefault(),
    ): Long? {
        if (!isManagedFileName(name)) return null
        val core = name.removePrefix(FILE_PREFIX).removeSuffix(FILE_SUFFIX)
        val format = SimpleDateFormat(NAME_PATTERN, Locale.US).apply {
            this.timeZone = timeZone
            isLenient = false
        }
        return runCatching { format.parse(core)?.time }.getOrNull()
    }

    /** 备份列表按时间新到旧排序；文件名解析不了时用服务器修改时间兜底。 */
    fun sortNewestFirst(files: List<WebDavFile>): List<WebDavFile> =
        files.distinctBy { it.name }.sortedWith(
            compareByDescending<WebDavFile> { parseTimestamp(it.name) ?: Long.MIN_VALUE }
                .thenByDescending { it.lastModified ?: "" }
                .thenByDescending { it.name },
        )

    /** 超过保留份数时应当删除的旧备份（最旧的在前）。 */
    fun expiredFiles(files: List<WebDavFile>, keep: Int): List<WebDavFile> {
        val sorted = sortNewestFirst(files)
        return if (sorted.size <= keep) emptyList() else sorted.drop(keep)
    }

    private val responseRegex =
        Regex("""(?is)<(?:[A-Za-z0-9_.-]+:)?response\b[^>]*>(.*?)</(?:[A-Za-z0-9_.-]+:)?response>""")
    private val collectionRegex = Regex("""(?is)<(?:[A-Za-z0-9_.-]+:)?collection\b""")

    private fun tagRegex(name: String) =
        Regex("""(?is)<(?:[A-Za-z0-9_.-]+:)?$name\b[^>]*>(.*?)</(?:[A-Za-z0-9_.-]+:)?$name>""")

    /**
     * 解析 WebDAV PROPFIND 的 multistatus XML。
     * 只返回 keyferry 目录内、本应用命名规则的备份文件，忽略目录本身与其他文件。
     */
    fun parsePropfind(xml: String, folder: HttpUrl): List<WebDavFile> {
        val found = LinkedHashMap<String, WebDavFile>()
        val hrefRegex = tagRegex("href")
        val lengthRegex = tagRegex("getcontentlength")
        val modifiedRegex = tagRegex("getlastmodified")
        for (match in responseRegex.findAll(xml)) {
            val block = match.groupValues[1]
            if (collectionRegex.containsMatchIn(block)) continue
            val hrefRaw = hrefRegex.find(block)?.groupValues?.get(1)
                ?.let(::unescapeXml)?.trim()
                ?.takeIf { it.isNotEmpty() } ?: continue
            val url = hrefRaw.toHttpUrlOrNull() ?: folder.resolve(hrefRaw) ?: continue
            val name = url.pathSegments.lastOrNull { it.isNotEmpty() } ?: continue
            if (!isManagedFileName(name)) continue
            val size = lengthRegex.find(block)?.groupValues?.get(1)?.trim()?.toLongOrNull()
            val modified = modifiedRegex.find(block)?.groupValues?.get(1)
                ?.let(::unescapeXml)?.trim()
            found[name] = WebDavFile(name = name, size = size, lastModified = modified)
        }
        return found.values.toList()
    }

    private fun unescapeXml(text: String): String =
        text.replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&apos;", "'")

    /** HTTP 状态码 → 可操作中文原因。 */
    fun httpErrorMessage(action: String, code: Int): String {
        val hint = when (code) {
            401 -> "用户名或密码错误（部分网盘需填写 WebDAV 应用专用密码，而不是登录密码）"
            403 -> "账号没有该目录的读写权限"
            404 -> "地址路径不存在，请检查 WebDAV 地址"
            405 -> "服务器不支持该操作，请确认地址是已开启 WebDAV 的目录，而不是网页地址"
            409 -> "目录不存在或路径冲突，请检查 WebDAV 地址"
            423 -> "文件被锁定，请稍后重试"
            507 -> "网盘空间不足"
            else -> "服务器返回 HTTP $code"
        }
        return "${action}失败：$hint"
    }

    /** 网络/证书异常 → 可操作中文原因。 */
    fun describeThrowable(t: Throwable): String = when (t) {
        is WebDavException -> t.message ?: "WebDAV 请求失败"
        is SSLException -> "HTTPS 证书校验失败（请检查域名/端口、手机系统时间，或安装该证书的 CA）"
        is UnknownHostException -> "域名解析失败（请检查网络和 WebDAV 地址）"
        is SocketTimeoutException -> "连接超时（请检查网络或服务器状态）"
        is ConnectException -> "无法连接到服务器（请检查地址、端口和网络）"
        is IOException -> t.message?.takeIf { it.isNotBlank() } ?: "网络错误"
        else -> t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
    }

    private fun networkError(action: String, t: Throwable): WebDavException =
        if (t is WebDavException) t else WebDavException("${action}失败：${describeThrowable(t)}")

    /**
     * 识别防火墙（WAF）拦截页。命中时返回可读原因，未命中返回 null。
     * 部分服务器启用了 WAF，上传请求会被拦截并返回 403 页面，实际不是目录权限问题。
     */
    fun wafBlockMessage(action: String, code: Int, body: String): String? {
        if (code != 403) return null
        val looksWaf = Regex("(?i)\\bwaf\\b").containsMatchIn(body) ||
            body.contains("web application firewall", ignoreCase = true) ||
            body.contains("modsecurity", ignoreCase = true) ||
            body.contains("coraza", ignoreCase = true)
        if (!looksWaf) return null
        return "${action}失败：请求被服务器防火墙（WAF）拦截，不是目录权限问题；" +
            "请在服务器或网盘后台放行该 WebDAV 地址"
    }

    /** 统一的失败原因：优先识别 WAF，其余按状态码给中文说明，纯文本响应才附摘要。 */
    private fun failure(action: String, response: Response): WebDavException {
        val code = response.code
        val body = runCatching { response.peekBody(4096).string() }.getOrNull().orEmpty()
        wafBlockMessage(action, code, body)?.let { return WebDavException(it) }
        val plain = body.replace(Regex("\\s+"), " ").trim()
        val detail = if (plain.isNotEmpty() && !plain.startsWith("<")) "（服务器返回：${plain.take(160)}）" else ""
        return WebDavException(httpErrorMessage(action, code) + detail)
    }

    // ---------------------------------------------------------------- HTTP 操作

    private fun Request.Builder.withAuth(config: WebDavConfig): Request.Builder = apply {
        if (config.user.isNotEmpty() || config.pass.isNotEmpty()) {
            header("Authorization", Credentials.basic(config.user, config.pass))
        }
    }

    private suspend fun Call.await(): Response = suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation { runCatching { cancel() } }
        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isActive) cont.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                if (cont.isActive) cont.resume(response) else response.close()
            }
        })
    }

    /**
     * 探测 keyferry 文件夹是否存在：true=存在，false=明确不存在，null=服务器未给出可判断的响应。
     * 用 PROPFIND Depth:0 而不是重复 MKCOL：部分网盘对已存在的目录做 MKCOL 会返回 403，
     * 被误判成「没有读写权限」。
     */
    private suspend fun folderExists(config: WebDavConfig, folder: HttpUrl): Boolean? =
        withContext(Dispatchers.IO) {
            val request = Request.Builder()
                .url(folder)
                .withAuth(config)
                .header("Depth", "0")
                .method("PROPFIND", PROPFIND_BODY.toRequestBody("application/xml; charset=utf-8".toMediaType()))
                .build()
            try {
                httpClient.newCall(request).await().use { response ->
                    when (response.code) {
                        in 200..299 -> true
                        404 -> false
                        else -> null
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                throw networkError("检查 keyferry 文件夹", t)
            }
        }

    /**
     * 创建 keyferry 文件夹；已存在视为成功。
     * 先检查是否已存在，避免对已有目录重复 MKCOL；若 MKCOL 返回非成功码，再确认一次是否其实已存在。
     */
    suspend fun ensureFolder(config: WebDavConfig): HttpUrl = withContext(Dispatchers.IO) {
        val folder = folderUrl(config.baseUrl)
        val existed = try {
            folderExists(config, folder)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
        if (existed == true) return@withContext folder
        val request = Request.Builder()
            .url(folder)
            .withAuth(config)
            .method("MKCOL", ByteArray(0).toRequestBody(null))
            .build()
        try {
            httpClient.newCall(request).await().use { response ->
                val code = response.code
                if (code in 200..299 || code == 405 || code == 301 || code == 302) return@withContext folder
                // 有些服务器对已存在目录返回 403/409，先确认目录确实存在再判断是否失败。
                val confirmed = try {
                    folderExists(config, folder)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    null
                }
                if (confirmed == true) return@withContext folder
                throw failure("创建 keyferry 文件夹", response)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            throw networkError("创建 keyferry 文件夹", t)
        }
    }

    suspend fun put(config: WebDavConfig, fileName: String, data: ByteArray): Unit = withContext(Dispatchers.IO) {
        val url = fileUrl(folderUrl(config.baseUrl), fileName)
        val request = Request.Builder()
            .url(url)
            .withAuth(config)
            .put(data.toRequestBody("application/octet-stream".toMediaType()))
            .build()
        try {
            httpClient.newCall(request).await().use { response ->
                if (!response.isSuccessful) throw failure("上传备份", response)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            throw networkError("上传备份", t)
        }
    }

    suspend fun list(config: WebDavConfig): List<WebDavFile> = withContext(Dispatchers.IO) {
        val folder = folderUrl(config.baseUrl)
        val request = Request.Builder()
            .url(folder)
            .withAuth(config)
            .header("Depth", "1")
            .method("PROPFIND", PROPFIND_BODY.toRequestBody("application/xml; charset=utf-8".toMediaType()))
            .build()
        try {
            httpClient.newCall(request).await().use { response ->
                val code = response.code
                if (code != 207 && code != 200) throw failure("读取网盘备份列表", response)
                val xml = response.body?.string().orEmpty()
                parsePropfind(xml, folder)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            throw networkError("读取网盘备份列表", t)
        }
    }

    suspend fun delete(config: WebDavConfig, fileName: String): Unit = withContext(Dispatchers.IO) {
        val url = fileUrl(folderUrl(config.baseUrl), fileName)
        val request = Request.Builder()
            .url(url)
            .withAuth(config)
            .delete()
            .build()
        try {
            httpClient.newCall(request).await().use { response ->
                if (!response.isSuccessful && response.code != 404) throw failure("删除旧备份", response)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            throw networkError("删除旧备份", t)
        }
    }

    suspend fun get(config: WebDavConfig, fileName: String): ByteArray = withContext(Dispatchers.IO) {
        val url = fileUrl(folderUrl(config.baseUrl), fileName)
        val request = Request.Builder()
            .url(url)
            .withAuth(config)
            .get()
            .build()
        try {
            httpClient.newCall(request).await().use { response ->
                if (!response.isSuccessful) throw failure("下载备份", response)
                response.body?.bytes() ?: throw WebDavException("下载备份失败：服务器返回空内容")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            throw networkError("下载备份", t)
        }
    }
}
