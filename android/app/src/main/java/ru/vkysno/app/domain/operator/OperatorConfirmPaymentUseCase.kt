package ru.vkysno.app.domain.operator

import ru.vkysno.app.domain.model.ConfirmPaymentDraft

interface OperatorConfirmPaymentUseCase {
    /**
     * Enqueues ORDER_CONFIRM_PAYMENT after SYNCED create, then flushes SyncEngine.
     * Requires [createOperationId] of the confirmed create outbox row (dependency).
     */
    suspend fun execute(
        draft: ConfirmPaymentDraft,
        createOperationId: String,
    ): OperatorConfirmResult
}
