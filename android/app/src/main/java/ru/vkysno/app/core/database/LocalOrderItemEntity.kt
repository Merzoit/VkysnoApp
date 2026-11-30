package ru.vkysno.app.core.database

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Frozen line snapshot for offline create. Catalog changes must not mutate these fields.
 */
@Entity(
    tableName = "local_order_item",
    foreignKeys = [
        ForeignKey(
            entity = LocalOrderEntity::class,
            parentColumns = ["orderUuid"],
            childColumns = ["orderUuid"],
            onDelete = ForeignKey.CASCADE,
            onUpdate = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(value = ["orderUuid"]),
        Index(value = ["productId"]),
    ],
)
data class LocalOrderItemEntity(
    @PrimaryKey val itemUuid: String,
    val orderUuid: String,
    val productId: String,
    val productNameSnapshot: String,
    /** Frozen unit price in kopecks. */
    val unitPriceKopecks: Long,
    /**
     * Station reference for the line.
     * Stores server station UUID when known; otherwise the stable station code
     * (HOT/COLD/GRILL) used in create payload snapshots.
     */
    val kitchenStationId: String,
    /** Explicit code frozen for REST client_snapshot.kitchen_station_code. */
    val kitchenStationCode: String,
    val quantity: Int,
    val comment: String,
    val menuVersion: Int,
)
