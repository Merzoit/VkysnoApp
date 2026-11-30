package ru.vkysno.app.core.database

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Local cache of a backend [KitchenTask] (one station's work on an order line).
 *
 * [taskId] = KitchenTask UUID (never confused with [orderItemId]).
 * HOT and COLD for the same dish are two rows.
 *
 * [serverStatus] = last server-confirmed status.
 * [localDesiredStatus] = last locally enqueued target while outbox unfinished; null when synced.
 */
@Entity(
    tableName = "kitchen_task_cache",
    indices = [
        Index(value = ["stationCode"]),
        Index(value = ["serverStatus"]),
        Index(value = ["orderId"]),
        Index(value = ["orderItemId"]),
        Index(value = ["updatedAtEpochMs"]),
    ],
)
data class KitchenItemEntity(
    @PrimaryKey val taskId: String,
    val orderItemId: String,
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
