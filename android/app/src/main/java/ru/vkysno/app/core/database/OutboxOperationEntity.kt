package ru.vkysno.app.core.database

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Durable outbox row. [operationId], [payload], and [payloadHash] are immutable after insert.
 * Retries must reuse the same identity and body — never mint a new operation_id.
 *
 * Do not put Device Token / JWT into [payload].
 */
@Entity(
    tableName = "outbox_operation",
    indices = [
        Index(value = ["status"]),
        Index(value = ["nextRetryAtEpochMs"]),
        Index(value = ["entityId"]),
        Index(value = ["deviceId"]),
        Index(value = ["dependsOnOperationId"]),
        Index(value = ["status", "nextRetryAtEpochMs"]),
    ],
)
data class OutboxOperationEntity(
    @PrimaryKey val operationId: String,
    val deviceId: String,
    val operationType: OutboxOperationType,
    /**
     * For kitchen: KitchenTask UUID when [targetKind]=KITCHEN_TASK;
     * legacy OrderItem UUID when [targetKind]=LEGACY_ITEM;
     * order UUID for create/payment.
     */
    val entityId: String,
    /** Frozen REST body, stored as a versioned ciphertext for CUSTOMER_REGISTER. */
    val payload: String,
    val payloadHash: String,
    val createdAtEpochMs: Long,
    val retryCount: Int = 0,
    val nextRetryAtEpochMs: Long? = null,
    val status: OutboxStatus = OutboxStatus.PENDING,
    val lastError: String? = null,
    val serverResult: String? = null,
    val dependsOnOperationId: String? = null,
    val claimedAtEpochMs: Long? = null,
    val claimedBy: String? = null,
    val leaseUntilEpochMs: Long? = null,
    /**
     * Default [OutboxTargetKind.LEGACY_ITEM] preserves pre-7.0.1 kitchen rows after migration.
     * New kitchen enqueues must set [OutboxTargetKind.KITCHEN_TASK].
     */
    val targetKind: OutboxTargetKind = OutboxTargetKind.LEGACY_ITEM,
)
