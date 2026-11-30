package ru.vkysno.app.core.database

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Kitchen board item cache (HOT/COLD/GRILL).
 *
 * [serverStatus] = last server-confirmed status.
 * [localDesiredStatus] = last locally enqueued target while outbox unfinished; null when synced.
 * Never treat [localDesiredStatus] as server-confirmed in UI.
 */
@Entity(
    tableName = "kitchen_item_cache",
    indices = [
        Index(value = ["stationCode"]),
        Index(value = ["serverStatus"]),
        Index(value = ["orderId"]),
        Index(value = ["updatedAtEpochMs"]),
    ],
)
data class KitchenItemEntity(
    @PrimaryKey val itemId: String,
    val orderId: String,
    val orderNumber: Long,
    val productName: String,
    val quantity: Int,
    val comment: String,
    val stationCode: String,
    /** Last confirmed status from server / REST. */
    val serverStatus: String,
    /** Desired status from durable outbox chain tip; null when no unfinished kitchen ops. */
    val localDesiredStatus: String?,
    val createdAt: String,
    val updatedAtEpochMs: Long,
    val cachedAtEpochMs: Long,
)
