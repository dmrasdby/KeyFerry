package com.keyferry.app.data

import androidx.room.Database
import androidx.room.RoomDatabase

@Database(entities = [Preset::class, LogEntry::class], version = 1, exportSchema = false)
abstract class KeyFerryDatabase : RoomDatabase() {
    abstract fun presetDao(): PresetDao
    abstract fun logDao(): LogDao
}
