package com.keyferry.app.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query

/** 日志 DAO。只按元数据查询，任何接口都不接收或返回正文。 */
@Dao
interface LogDao {
    @Insert
    suspend fun insert(entry: LogEntry)

    @Query("SELECT * FROM logs ORDER BY ts DESC LIMIT :limit")
    suspend fun recent(limit: Int): List<LogEntry>

    @Query("DELETE FROM logs")
    suspend fun clear()
}
