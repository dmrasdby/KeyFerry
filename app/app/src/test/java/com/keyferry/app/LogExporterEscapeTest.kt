package com.keyferry.app

import com.keyferry.app.data.LogEntry
import com.keyferry.app.log.LogExporter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** v0.9.3：JSONL 字符串转义与白名单字段校验。 */
class LogExporterEscapeTest {

    private fun entry(lv: String, link: String) = LogEntry(
        ts = 1L, lv = lv, code = 42, link = link,
        seq = 7, len = 10, ms = 3, a1 = 1, a2 = 2,
    )

    @Test
    fun `特殊字符被转义且仍是合法 JSON 行`() {
        val jsonl = LogExporter.toJsonl(listOf(entry("W\"\\", "ble\n")))
        assertTrue(jsonl.contains("\\\""))
        assertTrue(jsonl.contains("\\\\"))
        assertTrue(jsonl.contains("\\n"))
        // 一行一条，没有被换行符拆成两行
        assertEquals(1, jsonl.lines().filter { it.isNotBlank() }.size)
    }

    @Test
    fun `字段白名单不含任何正文键`() {
        val jsonl = LogExporter.toJsonl(listOf(entry("I", "ble")))
        listOf("text", "content", "payload", "title", "wifi_pass", "token", "pass")
            .forEach { assertFalse("不应出现 $it", jsonl.contains("\"$it\"")) }
        listOf("ts", "lv", "code", "link", "seq", "len", "ms", "a1", "a2")
            .forEach { assertTrue("应出现 $it", jsonl.contains("\"$it\"")) }
    }

    @Test
    fun `空列表导出空串`() {
        assertEquals("", LogExporter.toJsonl(emptyList()))
    }
}
