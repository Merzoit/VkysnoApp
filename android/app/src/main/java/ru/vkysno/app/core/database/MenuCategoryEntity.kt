package ru.vkysno.app.core.database

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "menu_category_cache",
    indices = [Index(value = ["sortOrder"])],
)
data class MenuCategoryEntity(
    @PrimaryKey val id: String,
    val name: String,
    val sortOrder: Int,
    val isActive: Boolean,
    /** Local wall-clock millis when this row was last written from a server snapshot. */
    val cachedAtEpochMs: Long,
)
