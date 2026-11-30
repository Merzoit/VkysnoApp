package ru.vkysno.app.core.sync

import ru.vkysno.app.core.database.KitchenItemDao
import ru.vkysno.app.core.database.KitchenItemEntity
import ru.vkysno.app.core.database.OutboxDao
import ru.vkysno.app.core.database.OutboxOperationEntity
import ru.vkysno.app.core.database.OutboxOperationType
import ru.vkysno.app.core.database.OutboxStatus
import ru.vkysno.app.core.database.OutboxTargetKind
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Maps Outbox kitchen rows to a concrete KitchenTask without UUID heuristics.
 *
 * - [OutboxTargetKind.KITCHEN_TASK]: `entityId == taskId`
 * - [OutboxTargetKind.LEGACY_ITEM]: `entityId == orderItemId`, bound only when
 *   station identity is unambiguous via device station + local cache
 *   (never auto-links the same legacy op to both HOT and COLD).
 */
@Singleton
class KitchenTaskOutboxLinker @Inject constructor(
    private val outboxDao: OutboxDao,
    private val kitchenItemDao: KitchenItemDao,
) {

    /**
     * Kitchen outbox ops for [task], oldest first (legacy + task-scoped).
     *
     * [deviceStationCode] scopes legacy binding to the device station when set.
     */
    suspend fun operationsForTask(
        task: KitchenItemEntity,
        deviceStationCode: String?,
    ): List<OutboxOperationEntity> {
        val taskOps = outboxDao.getByEntityId(task.taskId)
            .filter {
                it.operationType == OutboxOperationType.KITCHEN_ITEM_STATUS &&
                    it.targetKind == OutboxTargetKind.KITCHEN_TASK
            }
        val legacyOps = if (task.orderItemId.isBlank()) {
            emptyList()
        } else {
            outboxDao.getByEntityId(task.orderItemId)
                .filter {
                    it.operationType == OutboxOperationType.KITCHEN_ITEM_STATUS &&
                        it.targetKind == OutboxTargetKind.LEGACY_ITEM &&
                        legacyBelongsToTask(it, task, deviceStationCode)
                }
        }
        return (taskOps + legacyOps).sortedBy { it.createdAtEpochMs }
    }

    suspend fun unfinishedOperationsForTask(
        task: KitchenItemEntity,
        deviceStationCode: String?,
        excludingOperationId: String? = null,
    ): List<OutboxOperationEntity> =
        operationsForTask(task, deviceStationCode)
            .filter {
                it.operationId != excludingOperationId &&
                    it.status.isKitchenUnfinishedTip()
            }

    private fun OutboxStatus.isKitchenUnfinishedTip(): Boolean =
        this != OutboxStatus.CONFIRMED && this != OutboxStatus.FAILED_FINAL

    /**
     * Whether a LEGACY_ITEM op is uniquely bound to [task].
     *
     * Rules:
     * 1. entityId == task.orderItemId
     * 2. If [deviceStationCode] is set, it must equal [task].stationCode
     * 3. Local cache has this task at (orderItemId, stationCode)
     * 4. If several KitchenTasks share the OrderItem (HOT+COLD) → do not auto-bind
     */
    suspend fun legacyBelongsToTask(
        op: OutboxOperationEntity,
        task: KitchenItemEntity,
        deviceStationCode: String?,
    ): Boolean {
        if (op.operationType != OutboxOperationType.KITCHEN_ITEM_STATUS) return false
        if (op.targetKind != OutboxTargetKind.LEGACY_ITEM) return false
        if (op.entityId != task.orderItemId) return false
        if (task.orderItemId.isBlank() || task.stationCode.isBlank()) return false

        val deviceStation = deviceStationCode?.takeIf { it.isNotBlank() }
        if (deviceStation != null && deviceStation != task.stationCode) return false

        val stationMatch = kitchenItemDao.getByOrderItemIdAndStation(
            orderItemId = op.entityId,
            stationCode = task.stationCode,
        )
        if (stationMatch == null || stationMatch.taskId != task.taskId) return false

        val allForItem = kitchenItemDao.getByOrderItemId(op.entityId)
        if (allForItem.size > 1) return false
        return true
    }
}
