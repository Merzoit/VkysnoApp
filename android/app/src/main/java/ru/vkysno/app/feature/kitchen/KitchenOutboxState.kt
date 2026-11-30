package ru.vkysno.app.feature.kitchen

import ru.vkysno.app.core.database.KitchenItemDao
import ru.vkysno.app.core.database.OutboxStatus
import ru.vkysno.app.core.database.RegisteredDeviceDao
import ru.vkysno.app.core.sync.KitchenStatusPayloadFactory
import ru.vkysno.app.core.sync.KitchenTaskOutboxLinker
import ru.vkysno.app.domain.model.KitchenItemStatus
import ru.vkysno.app.domain.model.PendingKitchenStatusOp
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Reads durable kitchen outbox rows as pending UI state (survives process death).
 * Includes uniquely bound LEGACY_ITEM ops for the same KitchenTask.
 */
@Singleton
class KitchenOutboxState @Inject constructor(
    private val kitchenItemDao: KitchenItemDao,
    private val deviceDao: RegisteredDeviceDao,
    private val taskOutboxLinker: KitchenTaskOutboxLinker,
    private val payloadFactory: KitchenStatusPayloadFactory,
) {
    suspend fun pendingForItem(taskId: String): PendingKitchenStatusOp? {
        val task = kitchenItemDao.getById(taskId) ?: return null
        val deviceStation = deviceDao.get()?.kitchenStationCode
        val ops = taskOutboxLinker.operationsForTask(task, deviceStation)
        val active = ops.lastOrNull {
            it.status != OutboxStatus.CONFIRMED
        } ?: return null
        val target = payloadFactory.fromJson(active.payload)?.status
            ?.let { KitchenItemStatus.parse(it) }
            ?: return null
        val baseline = when (active.status) {
            OutboxStatus.CONFIRMED -> target
            else -> {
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
            itemId = taskId,
            targetStatus = target,
            operationId = active.operationId,
            baselineStatus = baseline,
            unknownResult = active.status == OutboxStatus.UNKNOWN_RESULT,
            idempotencyConflict = active.status == OutboxStatus.CONFLICT ||
                active.status == OutboxStatus.FAILED_FINAL,
        )
    }

    suspend fun syncLabel(taskId: String): KitchenSyncUiKind {
        val task = kitchenItemDao.getById(taskId) ?: return KitchenSyncUiKind.Synced
        val deviceStation = deviceDao.get()?.kitchenStationCode
        val ops = taskOutboxLinker.operationsForTask(task, deviceStation)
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
