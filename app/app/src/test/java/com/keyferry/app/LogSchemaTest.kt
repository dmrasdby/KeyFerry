package com.keyferry.app

import com.keyferry.app.data.LogEntry
import com.keyferry.app.log.LogExporter
import com.keyferry.app.log.Logger
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.reflect.full.memberProperties
import kotlin.reflect.full.declaredFunctions

/**
 * 🔴 红线机器保障：日志永不记录正文，且不提供正文开关。
 * 断言 LogEntry 字段白名单、Logger.append 参数白名单、导出 JSONL 不含禁词。
 */
class LogSchemaTest {

    private val forbidden = setOf("text", "content", "payload", "title", "wifi_pass", "token")

    @Test
    fun `LogEntry 字段集合等于白名单`() {
        val fields = LogEntry::class.memberProperties.map { it.name }.toSet() - "id"
        assertTrue("期望包含白名单全部字段，实际 $fields",
            fields.containsAll(LogEntry.FIELD_WHITELIST))
        assertTrue("白名单外不应有额外字段，实际 $fields",
            LogEntry.FIELD_WHITELIST.containsAll(fields))
        forbidden.forEach { assertFalse("日志实体不得含 $it", fields.contains(it)) }
    }

    @Test
    fun `Logger append 参数不含正文类字段`() {
        val append = Logger::class.declaredFunctions.first { it.name == "append" }
        val names = append.parameters.mapNotNull { it.name }.toSet() - "this"
        // 防空集假通过：至少应有白名单里的核心参数
        assertTrue("应含 lv/code/link，实际 $names",
            names.containsAll(setOf("lv", "code", "link")))
        forbidden.forEach { assertFalse("append 参数不得含 $it，实际 $names", names.contains(it)) }
    }

    @Test
    fun `导出的 JSONL 不含正文类字段名`() {
        val record = LogEntry(
            id = 1, ts = 123456L, lv = "I", code = 3004, link = "ble",
            seq = 7L, len = 842L, ms = 2L, a1 = 0L, a2 = 0L,
        )
        val jsonl = LogExporter.toJsonl(listOf(record))
        assertTrue(jsonl.contains("\"code\":3004"))
        forbidden.forEach { assertFalse("导出内容不得含 $it", jsonl.contains(it)) }
    }
}
