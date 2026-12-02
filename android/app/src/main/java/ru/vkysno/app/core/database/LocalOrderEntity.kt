package ru.vkysno.app.core.database

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Client-assigned order identity lives in [orderUuid] before and after server sync.
 * [syncStatus] is independent of [paymentStatus] and cooking status.
 */
@Entity(
    tableName = "local_order",
    foreignKeys = [ForeignKey(
        entity = LocalCustomerEntity::class, parentColumns = ["localId"], childColumns = ["customerLocalId"],
        onDelete = ForeignKey.RESTRICT,
    )],
    indices = [
        Index(value = ["syncStatus"]),
        Index(value = ["createOperationId"], unique = true),
        Index(value = ["updatedAtEpochMs"]),
        Index(value = ["customerLocalId"]),
    ],
)
data class LocalOrderEntity(
    @PrimaryKey val orderUuid: String,
    val serverNumber: Long?,
    val syncStatus: LocalOrderSyncStatus,
    /** Mirror of server payment_status; create offline stays UNPAID. */
    val paymentStatus: String,
    val previewTotalKopecks: Long,
    val serverTotalKopecks: Long?,
    val menuVersion: Int,
    /** Frozen ISO-8601 timestamp used in create payload. */
    val clientCreatedAt: String,
    val createOperationId: String,
    val createPayloadHash: String?,
    val createdAtEpochMs: Long,
    val updatedAtEpochMs: Long,
    val customerLocalId: String? = null,
)
