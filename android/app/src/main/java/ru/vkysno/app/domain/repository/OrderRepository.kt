package ru.vkysno.app.domain.repository

import ru.vkysno.app.domain.model.ConfirmPaymentDraft
import ru.vkysno.app.domain.model.CreateOrderDraft
import ru.vkysno.app.domain.model.OrderSummary

interface OrderRepository {
    suspend fun createOrder(draft: CreateOrderDraft): Result<OrderSummary>
    suspend fun confirmPayment(draft: ConfirmPaymentDraft): Result<OrderSummary>
}
