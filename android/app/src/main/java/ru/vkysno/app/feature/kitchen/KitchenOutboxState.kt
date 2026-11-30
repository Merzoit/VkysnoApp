package ru.vkysno.app.feature.kitchen

import ru.vkysno.app.core.database.OutboxDao
import ru.vkysno.app.core.database.OutboxOperationType
import ru.vkysno.app.core.database.OutboxStatus
import ru.vkysno.app.core.sync.KitchenStatusPayloadFactory
import ru.vkysno.app.domain.model.KitchenItemStatus
import ru.vkysno.app.domain.model.PendingKitchenStatusOp
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Reads durable kitchen outbox rows as pending UI state (survives process death).
 */
@Singleton
class KitchenOutboxState @Inject constructor(
    private val outboxDao: OutboxDao,
    private val payloadFactory: KitchenStatusPayloadFactory,
) {
    suspend fun pendingForItem(itemId: String): PendingKitchenStatusOp? {
        val ops = outboxDao.getByEntityId(itemId)
            .filter { it.operationType == OutboxOperationType.KITCHEN_ITEM_STATUS }
            .sortedBy { it.createdAtEpochMs }
        val active = ops.lastOrNull {
            it.status != OutboxStatus.CONFIRMED
        } ?: return null
        val target = payloadFactory.fromJson(active.payload)?.status
            ?.let { KitchenItemStatus.parse(it) }
            ?: return null
        val baseline = when (active.status) {
            OutboxStatus.CONFIRMED -> target
            else -> {
                // Approximate baseline as previous confirmed tip or NEW.
                val prev = ops.lastOrNull {
                    it.createdAtEpochMs < active.createdAtEpochMs &&
                        it.status == OutboxStatus.CONFIRMED
                }
                prev?.let { payloadFactory.fromJson(it.payload)?.status }
                    ?.let { KitchenItemStatus.parse(it) }
                    ?: KitchenItemStatus.NEW
            }
        }
        return PendingKitchenStatusOp(
            itemId = itemId,
            targetStatus = target,
            operationId = active.operationId,
            baselineStatus = baseline,
            unknownResult = active.status == OutboxStatus.UNKNOWN_RESULT,
            // Any CONFLICT freezes further mutations until resolved.
            idempotencyConflict = active.status == OutboxStatus.CONFLICT ||
                active.status == OutboxStatus.FAILED_FINAL,
        )
    }

    suspend fun syncLabel(itemId: String): KitchenSyncUiKind {
        val ops = outboxDao.getByEntityId(itemId)
            .filter { it.operationType == OutboxOperationType.KITCHEN_ITEM_STATUS }
        val active = ops.lastOrNull { it.status != OutboxStatus.CONFIRMED }
            ?: return KitchenSyncUiKind.Synced
        return when (active.status) {
            OutboxStatus.PENDING, OutboxStatus.RETRY_WAIT -> KitchenSyncUiKind.AwaitingSend
            OutboxStatus.IN_PROGRESS -> KitchenSyncUiKind.Sending
            OutboxStatus.UNKNOWN_RESULT -> KitchenSyncUiKind.UnknownResult
            OutboxStatus.CONFLICT -> KitchenSyncUiKind.Conflict
            OutboxStatus.FAILED_FINAL -> KitchenSyncUiKind.FailedFinal
            OutboxStatus.CONFIRMED -> KitchenSyncUiKind.Synced
        }
    }
}

enum class KitchenSyncUiKind {
    Synced,
    AwaitingSend,
    Sending,
    UnknownResult,
    Conflict,
    FailedFinal,
}
