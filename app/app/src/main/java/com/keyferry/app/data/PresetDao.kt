package com.keyferry.app.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

@Dao
interface PresetDao {
    @Query("SELECT * FROM presets ORDER BY pinned DESC, sort ASC, updatedAt DESC")
    fun observeAll(): Flow<List<Preset>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(preset: Preset)

    @Query("DELETE FROM presets WHERE id = :id")
    suspend fun delete(id: Int)

    @Query("DELETE FROM presets")
    suspend fun clear()

    /** 恢复备份：清空后整批写入，单事务保证不会中途留下半份数据。 */
    @Transaction
    suspend fun replaceAll(presets: List<Preset>) {
        clear()
        presets.forEach { upsert(it) }
    }
}
