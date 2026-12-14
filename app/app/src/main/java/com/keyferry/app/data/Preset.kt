package com.keyferry.app.data

import androidx.room.Entity
import androidx.room.PrimaryKey

/** 常用文本。App 本地为主，可同步到设备 flash（32 条 × 512B，见协议规范 §5）。 */
@Entity(tableName = "presets")
data class Preset(
    @PrimaryKey val id: Int,
    val title: String,
    val content: String,
    val group: String = "默认",
    val pinned: Boolean = false,
    val sort: Int = 0,
    val useCount: Int = 0,
    val updatedAt: Long = System.currentTimeMillis(),
    val syncedToDevice: Boolean = false,
)
