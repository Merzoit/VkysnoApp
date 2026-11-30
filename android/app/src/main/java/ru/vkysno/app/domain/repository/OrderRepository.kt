package ru.vkysno.app.domain.repository

import ru.vkysno.app.domain.model.ConfirmPaymentDraft
import ru.vkysno.app.domain.model.CreateOrderDraft
import ru.vkysno.app.domain.model.OrderSummary

/**
 * Direct HTTP order API. Operator Workflow must NOT call [createOrder] / [confirmPayment]:
 * use [ru.vkysno.app.domain.operator.OperatorCreateOrderUseCase] and
 * [ru.vkysno.app.domain.operator.OperatorConfirmPaymentUseCase] (Room + Outbox + SyncEngine).
 */
interface OrderRepository {
    suspend fun createOrder(draft: CreateOrderDraft): Result<OrderSummary>
    suspend fun confirmPayment(draft: ConfirmPaymentDraft): Result<OrderSummary>
}
