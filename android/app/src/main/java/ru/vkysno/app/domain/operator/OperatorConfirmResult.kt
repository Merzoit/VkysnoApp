package ru.vkysno.app.domain.operator

import ru.vkysno.app.domain.model.AppError
import ru.vkysno.app.domain.model.OrderSummary

sealed class OperatorConfirmResult {
    /** Payment outbox enqueued; waiting for send / server ack. */
    data class AwaitingSync(
        val orderUuid: String,
        val paymentOperationId: String,
    ) : OperatorConfirmResult()

    /** HTTP outcome unknown — retry same operation_id + payload. */
    data class UnknownResult(
        val orderUuid: String,
        val paymentOperationId: String,
        val message: String,
    ) : OperatorConfirmResult()

    data class Confirmed(val summary: OrderSummary) : OperatorConfirmResult()

    data class Conflict(
        val orderUuid: String,
        val paymentOperationId: String,
        val message: String,
    ) : OperatorConfirmResult()

    data class Failed(val error: AppError) : OperatorConfirmResult()
}
