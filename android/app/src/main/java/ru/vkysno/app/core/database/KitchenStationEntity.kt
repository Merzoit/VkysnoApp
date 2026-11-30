package ru.vkysno.app.core.database

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Cached kitchen station metadata.
 * Primary key is the server UUID; [code] is unique (HOT / COLD / GRILL).
 */
@Entity(
    tableName = "kitchen_station_cache",
    indices = [
        Index(value = ["code"], unique = true),
        Index(value = ["sortOrder"]),
    ],
)
data class KitchenStationEntity(
    @PrimaryKey val id: String,
    val code: String,
    val name: String,
    val sortOrder: Int,
    val isActive: Boolean,
    val cachedAtEpochMs: Long,
)
