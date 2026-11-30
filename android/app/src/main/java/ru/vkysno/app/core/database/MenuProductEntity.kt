package ru.vkysno.app.core.database

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "menu_product_cache",
    foreignKeys = [
        ForeignKey(
            entity = MenuCategoryEntity::class,
            parentColumns = ["id"],
            childColumns = ["categoryId"],
            onDelete = ForeignKey.CASCADE,
            onUpdate = ForeignKey.CASCADE,
        ),
        ForeignKey(
            entity = KitchenStationEntity::class,
            parentColumns = ["id"],
            childColumns = ["kitchenStationId"],
            onDelete = ForeignKey.RESTRICT,
            onUpdate = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(value = ["categoryId"]),
        Index(value = ["kitchenStationId"]),
        Index(value = ["isActive", "isAvailable"]),
    ],
)
data class MenuProductEntity(
    @PrimaryKey val id: String,
    val categoryId: String,
    val name: String,
    val description: String?,
    /** Price in integer kopecks — never Float/Double. */
    val priceKopecks: Long,
    val kitchenStationId: String,
    /** Denormalized code for offline order snapshots without a join. */
    val kitchenStationCode: String,
    val isActive: Boolean,
    val isAvailable: Boolean,
    val cachedAtEpochMs: Long,
)
