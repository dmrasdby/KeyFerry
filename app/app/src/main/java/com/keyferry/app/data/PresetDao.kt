package com.keyferry.app.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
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
}
