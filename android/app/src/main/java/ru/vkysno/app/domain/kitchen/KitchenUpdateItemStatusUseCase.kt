package ru.vkysno.app.domain.kitchen

import ru.vkysno.app.domain.model.AppError
import ru.vkysno.app.domain.model.KitchenItem
import ru.vkysno.app.domain.model.KitchenItemStatus

sealed class KitchenUpdateResult {
    data class AwaitingSync(
        val item: KitchenItem,
        val operationId: String,
        val targetStatus: KitchenItemStatus,
    ) : KitchenUpdateResult()

    data class UnknownResult(
        val item: KitchenItem,
        val operationId: String,
        val targetStatus: KitchenItemStatus,
        val message: String,
    ) : KitchenUpdateResult()

    data class Confirmed(val item: KitchenItem) : KitchenUpdateResult()

    data class Conflict(
        val item: KitchenItem,
        val operationId: String,
        val message: String,
    ) : KitchenUpdateResult()

    data class Failed(val error: AppError) : KitchenUpdateResult()
}

interface KitchenUpdateItemStatusUseCase {
    /**
     * Enqueues durable [OutboxOperationType.KITCHEN_ITEM_STATUS] for a KitchenTask
     * ([taskId]) and flushes SyncEngine. Chains offline transitions via dependsOn
     * only within the same task (HOT ≠ COLD).
     */
    suspend fun execute(
        taskId: String,
        targetStatus: KitchenItemStatus,
    ): KitchenUpdateResult
}
