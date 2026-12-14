package com.keyferry.app

import com.keyferry.app.backup.BackupManager
import com.keyferry.app.data.Preset
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** BackupManager 的 JVM 单测：加解密往返、错误密码、JSON 往返、损坏数据、凭据不泄漏。 */
class BackupManagerTest {

    private fun preset(id: Int, title: String, content: String) = Preset(
        id = id,
        title = title,
        content = content,
        group = "工作组",
        pinned = id == 1,
        sort = id * 10,
        useCount = id + 3,
        updatedAt = 1_700_000_000_000L + id,
        syncedToDevice = id % 2 == 0,
    )

    @Test
    fun `加密解密往返一致`() {
        val plain = "摆渡键盘加密备份测试\nKeyFerry backup 123".toByteArray(Charsets.UTF_8)
        val password = "correct horse battery staple".toCharArray()

        val cipher = BackupManager.encrypt(plain, password)
        val decrypted = BackupManager.decrypt(cipher, password)

        assertArrayEquals(plain, decrypted)
    }

    @Test
    fun `密文带KFB1魔数与saltIV前缀`() {
        val plain = "hi".toByteArray(Charsets.UTF_8)
        val cipher = BackupManager.encrypt(plain, "pw".toCharArray())

        assertEquals("KFB1", String(cipher.copyOfRange(0, 4), Charsets.US_ASCII))
        // 4 魔数 + 16 salt + 12 IV + 至少 16 字节 GCM tag
        assertTrue(cipher.size >= 4 + 16 + 12 + 16)
    }

    @Test
    fun `错误密码解密抛异常`() {
        val cipher = BackupManager.encrypt("secret".toByteArray(Charsets.UTF_8), "right".toCharArray())

        assertThrows(Exception::class.java) {
            BackupManager.decrypt(cipher, "wrong".toCharArray())
        }
    }

    @Test
    fun `serializeParse往返保留类型与多条Preset`() {
        val settings = linkedMapOf<String, Any?>(
            "boolTrue" to true,
            "boolFalse" to false,
            "intValue" to 42,
            "longValue" to 9_876_543_210L,
            "stringValue" to "中文字符串",
            "nullValue" to null,
        )
        val presets = listOf(
            preset(1, "第一条", "内容 A"),
            preset(2, "第二条", "内容 B"),
        )

        val json = BackupManager.serialize(settings, presets)
        val payload = BackupManager.parse(json)

        assertEquals(settings, payload.settings)
        assertEquals(true, payload.settings["boolTrue"])
        assertEquals(42, payload.settings["intValue"])
        assertEquals(9_876_543_210L, payload.settings["longValue"])
        assertEquals("中文字符串", payload.settings["stringValue"])
        assertEquals(null, payload.settings["nullValue"])
        assertTrue(payload.settings.containsKey("nullValue"))

        assertEquals(2, payload.presets.size)
        assertEquals(presets[0], payload.presets[0])
        assertEquals(presets[1], payload.presets[1])
    }

    @Test
    fun `序列化JSON含约定字段名`() {
        val json = BackupManager.serialize(
            mapOf("k" to "v"),
            listOf(preset(1, "标题", "正文")),
        )
        listOf("format", "version", "createdAt", "settings", "presets",
            "id", "title", "content", "group", "pinned", "sort",
            "useCount", "updatedAt", "syncedToDevice").forEach {
            assertTrue("JSON 应含字段 $it", json.contains("\"$it\""))
        }
        assertTrue(json.contains("keyferry-backup"))
    }

    @Test
    fun `短数据和损坏密文解密抛异常`() {
        // 带 KFB1 魔数但长度不足（缺 salt/IV/tag）→ 视为加密数据，抛异常
        assertThrows(Exception::class.java) {
            BackupManager.decrypt("KFB1short".toByteArray(Charsets.US_ASCII), "pw".toCharArray())
        }
        assertThrows(Exception::class.java) {
            BackupManager.decrypt("KFB1".toByteArray(Charsets.US_ASCII), "pw".toCharArray())
        }

        val cipher = BackupManager.encrypt("payload".toByteArray(Charsets.UTF_8), "pw".toCharArray())
        // 密文位翻转，GCM tag 校验必失败
        val corrupted = cipher.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte() }
        assertThrows(Exception::class.java) {
            BackupManager.decrypt(corrupted, "pw".toCharArray())
        }
    }

    @Test
    fun `JSON明文可见字段名但密文不含密码明文`() {
        val password = listOf("KeyFerry", "Test", "2026").joinToString("-")
        val json = BackupManager.serialize(
            mapOf("wifi_pass" to "wpa2-key"),
            listOf(preset(1, "标题", "正文内容")),
        )

        // 明文 JSON 里能找到字段名
        assertTrue(json.contains("\"settings\""))
        assertTrue(json.contains("\"presets\""))
        assertTrue(json.contains("\"title\""))
        assertTrue(json.contains("\"content\""))

        // 加密后字节里找不到密码明文（连续 ASCII 字节序列）
        val cipher = BackupManager.encrypt(json.toByteArray(Charsets.UTF_8), password.toCharArray())
        assertFalse(containsAsciiSequence(cipher, password))
        assertFalse(containsAsciiSequence(cipher, "wpa2-key"))
    }

    @Test
    fun `isEncrypted正确区分加密与明文`() {
        val plain = "{\"format\":\"keyferry-backup\",\"version\":1}".toByteArray(Charsets.UTF_8)
        assertFalse("明文不应被识别为加密", BackupManager.isEncrypted(plain))
        assertFalse("空数据不应被识别为加密", BackupManager.isEncrypted(ByteArray(0)))
        assertFalse("不足 4 字节不应被识别为加密",
            BackupManager.isEncrypted("KFB".toByteArray(Charsets.US_ASCII)))

        val cipher = BackupManager.encrypt(plain, "pw".toCharArray())
        assertTrue("KFB1 开头应被识别为加密", BackupManager.isEncrypted(cipher))

        // 魔数被破坏后不再视为加密（按明文处理）
        val badMagic = cipher.copyOf().also { it[0] = 'X'.code.toByte() }
        assertFalse(BackupManager.isEncrypted(badMagic))
    }

    @Test
    fun `明文decrypt原样返回`() {
        val plain = "{\"format\":\"keyferry-backup\",\"settings\":{}}".toByteArray(Charsets.UTF_8)
        assertArrayEquals(plain, BackupManager.decrypt(plain, "任意密码".toCharArray()))
        assertArrayEquals(plain, BackupManager.decrypt(plain, CharArray(0)))
        // 任意非魔数字节（含空数组）同样原样返回，且不校验密码
        val junk = ByteArray(3) { it.toByte() }
        assertArrayEquals(junk, BackupManager.decrypt(junk, "pw".toCharArray()))
        assertArrayEquals(ByteArray(0), BackupManager.decrypt(ByteArray(0), "pw".toCharArray()))
    }

    @Test
    fun `明文备份真实链路isEncryptdecryptparse往返一致`() {
        val settings = linkedMapOf<String, Any?>(
            "boolTrue" to true,
            "boolFalse" to false,
            "intValue" to 42,
            "longValue" to 9_876_543_210L,
            "stringValue" to "中文字符串",
            "nullValue" to null,
        )
        val presets = listOf(
            preset(1, "第一条", "内容 A"),
            preset(2, "第二条", "内容 B"),
        )

        // 用真实 serialize() 输出走「明文备份 → 恢复」完整链路
        val plain = BackupManager.serialize(settings, presets).toByteArray(Charsets.UTF_8)

        assertFalse("serialize 输出不应带 KFB1 魔数", BackupManager.isEncrypted(plain))
        assertArrayEquals(plain, BackupManager.decrypt(plain, "任意密码".toCharArray()))

        val payload = BackupManager.parse(String(plain, Charsets.UTF_8))
        assertEquals(settings, payload.settings)
        assertEquals(presets, payload.presets)
        assertEquals(true, payload.settings["boolTrue"])
        assertEquals(false, payload.settings["boolFalse"])
        assertEquals(42, payload.settings["intValue"])
        assertEquals(9_876_543_210L, payload.settings["longValue"])
        assertEquals("中文字符串", payload.settings["stringValue"])
        assertEquals(null, payload.settings["nullValue"])
        assertTrue(payload.settings.containsKey("nullValue"))
        assertEquals(2, payload.presets.size)
        assertEquals(presets[0], payload.presets[0])
        assertEquals(presets[1], payload.presets[1])
    }

    /** 在二进制里查找一段 ASCII 是否以连续字节出现。 */
    private fun containsAsciiSequence(haystack: ByteArray, needle: String): Boolean {
        val n = needle.toByteArray(Charsets.US_ASCII)
        if (n.isEmpty() || n.size > haystack.size) return false
        outer@ for (i in 0..haystack.size - n.size) {
            for (j in n.indices) {
                if (haystack[i + j] != n[j]) continue@outer
            }
            return true
        }
        return false
    }
}
