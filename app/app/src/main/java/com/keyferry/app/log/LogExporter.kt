package com.keyferry.app.log

import com.keyferry.app.data.LogEntry

/**
 * 把日志导出为 JSONL。字段严格只有契约 §6 白名单，不含任何正文。
 * v0.9.3：字符串字段转义，避免 lv/link 里的特殊字符破坏 JSONL。
 */
object LogExporter {

    fun toJsonl(records: List<LogEntry>): String = buildString {
        for (r in records) {
            append('{')
            append("\"ts\":").append(r.ts).append(',')
            append("\"lv\":\"").append(escape(r.lv)).append("\",")
            append("\"code\":").append(r.code).append(',')
            append("\"link\":\"").append(escape(r.link)).append("\",")
            append("\"seq\":").append(r.seq).append(',')
            append("\"len\":").append(r.len).append(',')
            append("\"ms\":").append(r.ms).append(',')
            append("\"a1\":").append(r.a1).append(',')
            append("\"a2\":").append(r.a2)
            append("}\n")
        }
    }

    private fun escape(s: String): String = buildString {
        for (c in s) when (c) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> if (c < ' ') append("\\u%04x".format(c.code)) else append(c)
        }
    }
}
