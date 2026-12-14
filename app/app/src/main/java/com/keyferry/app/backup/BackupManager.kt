package com.keyferry.app.backup

import com.keyferry.app.data.Preset
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URI
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/** 备份数据的内存表示：设置项 + 常用文本。 */
data class BackupPayload(val settings: Map<String, Any?>, val presets: List<Preset>)

/**
 * 加密备份 / 恢复：JSON 序列化 + AES-256-GCM 加密 + WebDAV 上传下载。
 *
 * 加密格式（字节序）：
 *   "KFB1"(4B) | salt(16B) | IV(12B) | AES-GCM 密文(含 128bit tag)
 * 密钥由 PBKDF2（HMAC-SHA256，120000 次迭代，256bit）从 password + salt 派生。
 *
 * 安全约定：不打印 / 不记录密码、WebDAV 凭据或任何正文。
 */
object BackupManager {

    private const val MAGIC = "KFB1"
    private const val MAGIC_BYTES = 4
    private const val SALT_LEN = 16
    private const val IV_LEN = 12
    private const val ITERATIONS = 120_000
    private const val KEY_BITS = 256
    private const val TAG_BITS = 128
    private const val TIMEOUT_SECONDS = 20L

    private val magicAscii = MAGIC.toByteArray(Charsets.US_ASCII)


    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .readTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .writeTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .callTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .build()

    // ---------------------------------------------------------------- 序列化

    /**
     * 输出 UTF-8 JSON 字符串：
     * {"format":"keyferry-backup","version":1,"createdAt":<毫秒>,"settings":{...},"presets":[...]}
     * settings 的 Boolean/Number/String 保型；null 写成 JSON null。
     */
    fun serialize(settings: Map<String, Any?>, presets: List<Preset>): String = buildJsonObject {
        put("format", JsonPrimitive("keyferry-backup"))
        put("version", JsonPrimitive(1))
        put("createdAt", JsonPrimitive(System.currentTimeMillis()))
        putJsonObject("settings") {
            for ((key, value) in settings) {
                when (value) {
                    null -> put(key, JsonNull)
                    is Boolean -> put(key, JsonPrimitive(value))
                    is Number -> put(key, JsonPrimitive(value))
                    is String -> put(key, JsonPrimitive(value))
                    // 未知类型降级为字符串，避免把任意对象写进备份
                    else -> put(key, JsonPrimitive(value.toString()))
                }
            }
        }
        putJsonArray("presets") {
            for (p in presets) {
                addJsonObject {
                    put("id", JsonPrimitive(p.id))
                    put("title", JsonPrimitive(p.title))
                    put("content", JsonPrimitive(p.content))
                    put("group", JsonPrimitive(p.group))
                    put("pinned", JsonPrimitive(p.pinned))
                    put("sort", JsonPrimitive(p.sort))
                    put("useCount", JsonPrimitive(p.useCount))
                    put("updatedAt", JsonPrimitive(p.updatedAt))
                    put("syncedToDevice", JsonPrimitive(p.syncedToDevice))
                }
            }
        }
    }.toString()

    /** 把 serialize 的输出解析回对象；缺字段用 Preset 的默认值兜底。 */
    fun parse(json: String): BackupPayload {
        val root = Json.Default.parseToJsonElement(json).jsonObject

        val settingsObj = root["settings"]?.jsonObject ?: JsonObject(emptyMap())
        val settings = LinkedHashMap<String, Any?>()
        for ((key, element) in settingsObj) {
            settings[key] = element.toAny()
        }

        val presetsArr = root["presets"]?.jsonArray ?: JsonArray(emptyList())
        val presets = ArrayList<Preset>(presetsArr.size)
        for (element in presetsArr) {
            val o = element.jsonObject
            presets += Preset(
                id = o.int("id"),
                title = o.text("title"),
                content = o.text("content"),
                group = o.optText("group", "默认"),
                pinned = o.optBoolean("pinned", false),
                sort = o.optInt("sort", 0),
                useCount = o.optInt("useCount", 0),
                updatedAt = o.optLong("updatedAt", 0L),
                syncedToDevice = o.optBoolean("syncedToDevice", false),
            )
        }

        return BackupPayload(settings, presets)
    }

    /** 数字还原：能塞进 Int 的用 Int，否则 Long；带小数点/指数用 Double。与 org.json 行为一致。 */
    private fun numberValue(raw: String): Any = when {
        raw.contains('.') || raw.contains('e') || raw.contains('E') ->
            raw.toDoubleOrNull() ?: 0.0
        else -> {
            val long = raw.toLongOrNull() ?: 0L
            if (long in Int.MIN_VALUE..Int.MAX_VALUE) long.toInt() else long
        }
    }

    private fun JsonElement.toAny(): Any? = when (this) {
        JsonNull -> null
        is JsonPrimitive -> when {
            isString -> content
            // 必须先判布尔：字面量 "true"/"false" 含字母 e，不能走数字推断
            content == "true" || content == "false" -> content.toBooleanStrict()
            else -> numberValue(content)
        }
        // 嵌套对象/数组降级为 JSON 文本，settings 只存标量
        else -> toString()
    }

    private fun JsonObject.text(name: String): String =
        this[name]?.jsonPrimitive?.content ?: error("missing field: $name")

    private fun JsonObject.int(name: String): Int =
        this[name]?.jsonPrimitive?.content?.toIntOrNull() ?: error("missing/invalid field: $name")

    private fun JsonObject.optText(name: String, default: String): String =
        this[name]?.jsonPrimitive?.content ?: default

    private fun JsonObject.optInt(name: String, default: Int): Int =
        this[name]?.jsonPrimitive?.content?.toIntOrNull() ?: default

    private fun JsonObject.optLong(name: String, default: Long): Long =
        this[name]?.jsonPrimitive?.content?.toLongOrNull() ?: default

    private fun JsonObject.optBoolean(name: String, default: Boolean): Boolean =
        this[name]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: default

    // ---------------------------------------------------------------- 加解密

    /**
     * 判断备份数据是否加密：前 4 字节为 "KFB1" 魔数即视为加密，否则视为明文。
     * 长度不足 4 字节时返回 false。
     */
    fun isEncrypted(data: ByteArray): Boolean =
        data.size >= MAGIC_BYTES && data.copyOfRange(0, MAGIC_BYTES).contentEquals(magicAscii)

    /** 加密：KFB1 魔数 + 16B salt + 12B IV + AES-GCM 密文（含 tag）。 */
    fun encrypt(plain: ByteArray, password: CharArray): ByteArray {
        val salt = ByteArray(SALT_LEN).also { SecureRandom().nextBytes(it) }
        val iv = ByteArray(IV_LEN).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, deriveKey(password, salt), GCMParameterSpec(TAG_BITS, iv))
        val encrypted = cipher.doFinal(plain)

        val out = ByteArray(MAGIC_BYTES + SALT_LEN + IV_LEN + encrypted.size)
        magicAscii.copyInto(out, 0)
        salt.copyInto(out, MAGIC_BYTES)
        iv.copyInto(out, MAGIC_BYTES + SALT_LEN)
        encrypted.copyInto(out, MAGIC_BYTES + SALT_LEN + IV_LEN)
        return out
    }

    /**
     * 解密：明文备份（非 KFB1 魔数）直接原样返回；
     * 加密备份校验魔数与最小长度，密码错误或数据损坏时由 GCM 校验失败抛异常
     * （AEADBadTagException），不返回任何明文。
     */
    fun decrypt(data: ByteArray, password: CharArray): ByteArray {
        // 明文兼容：备份时未填密码的文件不加密，无需密码直接返回原始字节
        if (!isEncrypted(data)) return data

        // 最小长度 = 魔数 + salt + IV + 128bit tag（可空明文）
        val minLength = MAGIC_BYTES + SALT_LEN + IV_LEN + (TAG_BITS / 8)
        if (data.size < minLength) throw IllegalArgumentException("backup data too short")

        if (!data.copyOfRange(0, MAGIC_BYTES).contentEquals(magicAscii)) {
            throw IllegalArgumentException("invalid backup magic")
        }

        val salt = data.copyOfRange(MAGIC_BYTES, MAGIC_BYTES + SALT_LEN)
        val iv = data.copyOfRange(MAGIC_BYTES + SALT_LEN, MAGIC_BYTES + SALT_LEN + IV_LEN)
        val encrypted = data.copyOfRange(MAGIC_BYTES + SALT_LEN + IV_LEN, data.size)

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, deriveKey(password, salt), GCMParameterSpec(TAG_BITS, iv))
        return cipher.doFinal(encrypted)
    }

    private fun deriveKey(password: CharArray, salt: ByteArray): SecretKeySpec {
        val spec = PBEKeySpec(password, salt, ITERATIONS, KEY_BITS)
        val factory = SecretKeyFactory.getInstance("PBKDF2With" + "HmacSHA256")
        val keyBytes = factory.generateSecret(spec).encoded
        spec.clearPassword()
        return SecretKeySpec(keyBytes, "AES")
    }

    // ---------------------------------------------------------------- WebDAV

    /** 用 PUT 上传字节到用户给出的完整文件 URL；非 http/https 直接返回失败。 */
    suspend fun webdavPut(url: String, user: String, pass: String, data: ByteArray): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                requireHttpUrl(url)
                val body = data.toRequestBody("application/octet-stream".toMediaType())
                val request = Request.Builder()
                    .url(url)
                    .header("Authorization", Credentials.basic(user, pass))
                    .put(body)
                    .build()
                httpClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) error("HTTP ${response.code}")
                }
                Unit
            }
        }

    /** 用 GET 从用户给出的完整文件 URL 下载字节；非 http/https 直接返回失败。 */
    suspend fun webdavGet(url: String, user: String, pass: String): Result<ByteArray> =
        withContext(Dispatchers.IO) {
            runCatching {
                requireHttpUrl(url)
                val request = Request.Builder()
                    .url(url)
                    .header("Authorization", Credentials.basic(user, pass))
                    .get()
                    .build()
                httpClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) error("HTTP ${response.code}")
                    response.body?.bytes() ?: error("empty response body")
                }
            }
        }

    private fun requireHttpUrl(url: String) {
        val scheme = URI.create(url).scheme?.lowercase()
        require(scheme == "http" || scheme == "https") { "WebDAV URL must be http/https" }
    }
}
