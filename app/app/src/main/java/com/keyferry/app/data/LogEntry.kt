package com.keyferry.app.data

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * 日志实体。字段白名单严格等于 docs/协议规范.md §6：
 * ts / lv / code / link / seq / len / ms / a1 / a2，共 9 个。
 *
 * 🔴 红线：日志永不记录正文，且不提供正文开关。
 * 本实体**不得**新增 text / content / payload / title / wifi_pass / token 等字段。
 * LogSchemaTest 会反射断言字段名集合 == 白名单集合。
 */
@Entity(tableName = "logs")
data class LogEntry(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    @ColumnInfo(name = "ts") val ts: Long,
    @ColumnInfo(name = "lv") val lv: String,
    @ColumnInfo(name = "code") val code: Int,
    @ColumnInfo(name = "link") val link: String,
    @ColumnInfo(name = "seq") val seq: Long,
    @ColumnInfo(name = "len") val len: Long,
    @ColumnInfo(name = "ms") val ms: Long,
    @ColumnInfo(name = "a1") val a1: Long,
    @ColumnInfo(name = "a2") val a2: Long,
) {
    companion object {
        /** 白名单，供测试与导出校验使用 */
        val FIELD_WHITELIST = setOf(
            "ts", "lv", "code", "link", "seq", "len", "ms", "a1", "a2"
        )
    }
}
