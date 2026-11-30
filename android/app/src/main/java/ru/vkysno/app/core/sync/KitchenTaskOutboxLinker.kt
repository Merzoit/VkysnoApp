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
     * [deviceStationCode] is required to disambiguate multi-station dishes;
     * when null and multiple stations exist for the same OrderItem, legacy ops
     * are not attributed.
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

    /**
     * Tip statuses that still affect dependsOn / localDesired (includes CONFLICT block).
     */
    private fun OutboxStatus.isKitchenUnfinishedTip(): Boolean =
        this != OutboxStatus.CONFIRMED && this != OutboxStatus.FAILED_FINAL

    /**
     * Whether a LEGACY_ITEM op is uniquely bound to [task].
     *
     * Rules:
     * 1. entityId == task.orderItemId
     * 2. Local cache has this task at (orderItemId, stationCode)
     * 3. If several KitchenTasks share the OrderItem (HOT+COLD) → **do not**
     *    auto-bind (legacy outbox has no station field; never guess HOT vs COLD).
     *    Single-station kitchen devices only cache their station → size==1 in practice.
     *
     * [deviceStationCode] is reserved for callers / future station-tagged legacy rows;
     * it must not invent a HOT↔COLD link by itself.
     */
    suspend fun legacyBelongsToTask(
        op: OutboxOperationEntity,
        task: KitchenItemEntity,
        @Suppress("UNUSED_PARAMETER") deviceStationCode: String?,
    ): Boolean {
        if (op.operationType != OutboxOperationType.KITCHEN_ITEM_STATUS) return false
        if (op.targetKind != OutboxTargetKind.LEGACY_ITEM) return false
        if (op.entityId != task.orderItemId) return false
        if (task.orderItemId.isBlank() || task.stationCode.isBlank()) return false

        val stationMatch = kitchenItemDao.getByOrderItemIdAndStation(
            orderItemId = op.entityId,
            stationCode = task.stationCode,
        )
        if (stationMatch == null || stationMatch.taskId != task.taskId) return false

        val allForItem = kitchenItemDao.getByOrderItemId(op.entityId)
        // Ambiguous multi-station dish: refuse automatic attribution.
        if (allForItem.size > 1) return false
        return true
    }
}
