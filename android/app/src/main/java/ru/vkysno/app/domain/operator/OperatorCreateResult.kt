package ru.vkysno.app.domain.operator

import ru.vkysno.app.core.database.LocalOrderSyncStatus
import ru.vkysno.app.domain.model.AppError
import ru.vkysno.app.domain.model.OrderSummary

sealed class OperatorCreateResult {
    /** Local Room + Outbox committed; server not yet confirmed (or flush still pending). */
    data class AwaitingSync(
        val orderUuid: String,
        val createOperationId: String,
        val previewTotalKopecks: Long,
        val syncStatus: LocalOrderSyncStatus,
    ) : OperatorCreateResult()

    data class Synced(val summary: OrderSummary) : OperatorCreateResult()

    data class Conflict(
        val orderUuid: String,
        val createOperationId: String,
        val previewTotalKopecks: Long,
        val message: String,
    ) : OperatorCreateResult()

    data class Failed(val error: AppError) : OperatorCreateResult()
}
