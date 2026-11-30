package ru.vkysno.app.domain.operator

import ru.vkysno.app.core.database.LocalOrderSyncStatus
import ru.vkysno.app.domain.model.AppError
import ru.vkysno.app.domain.model.OrderSummary

sealed class OperatorCreateResult {
    /** Local Room + Outbox committed; awaiting send or server ack (not an unknown HTTP result). */
    data class AwaitingSync(
        val orderUuid: String,
        val createOperationId: String,
        val previewTotalKopecks: Long,
        val syncStatus: LocalOrderSyncStatus,
    ) : OperatorCreateResult()

    /** Prior HTTP outcome unknown — retry identical operation_id + payload. */
    data class UnknownResult(
        val orderUuid: String,
        val createOperationId: String,
        val previewTotalKopecks: Long,
        val message: String,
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
