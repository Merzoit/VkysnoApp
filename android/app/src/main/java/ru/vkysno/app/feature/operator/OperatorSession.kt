package ru.vkysno.app.feature.operator

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import ru.vkysno.app.domain.model.CartSnapshot
import ru.vkysno.app.domain.model.MenuProduct
import ru.vkysno.app.domain.model.OrderSummary
import ru.vkysno.app.domain.model.PendingOrderOperation
import ru.vkysno.app.domain.operator.CartCalculator
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * In-memory operator cart and pending create/payment operation ids.
 * Not persisted to Room (offline sync is out of scope).
 */
@Singleton
class OperatorSession @Inject constructor() {
    private val _cart = MutableStateFlow(CartSnapshot())
    val cart: StateFlow<CartSnapshot> = _cart.asStateFlow()

    private val _pending = MutableStateFlow<PendingOrderOperation?>(null)
    val pending: StateFlow<PendingOrderOperation?> = _pending.asStateFlow()

    private val _lastResult = MutableStateFlow<OrderSummary?>(null)
    val lastResult: StateFlow<OrderSummary?> = _lastResult.asStateFlow()

    fun addProduct(product: MenuProduct) {
        _cart.update { CartCalculator.addProduct(it, product) }
    }

    fun increase(productId: String) {
        _cart.update { CartCalculator.increase(it, productId) }
    }

    fun decrease(productId: String) {
        _cart.update { CartCalculator.decrease(it, productId) }
    }

    fun remove(productId: String) {
        _cart.update { CartCalculator.remove(it, productId) }
    }

    fun clearCart() {
        _cart.value = CartCalculator.clear()
        _pending.value = null
    }

    fun beginCheckoutIfNeeded(): PendingOrderOperation {
        val existing = _pending.value
        if (existing != null && existing.createdOrder == null) {
            return existing
        }
        if (existing != null && existing.unknownCreateResult) {
            return existing
        }
        val created = PendingOrderOperation(
            orderId = UUID.randomUUID().toString(),
            createOperationId = UUID.randomUUID().toString(),
            paymentOperationId = null,
            createdOrder = null,
        )
        _pending.value = created
        return created
    }

    fun markCreateUnknown() {
        _pending.update { it?.copy(unknownCreateResult = true) }
    }

    fun markCreateSuccess(order: OrderSummary) {
        _pending.update {
            val paymentOp = it?.paymentOperationId ?: UUID.randomUUID().toString()
            (it ?: PendingOrderOperation(
                orderId = order.id,
                createOperationId = UUID.randomUUID().toString(),
                paymentOperationId = paymentOp,
                createdOrder = order,
            )).copy(
                orderId = order.id,
                createdOrder = order,
                unknownCreateResult = false,
                paymentOperationId = paymentOp,
            )
        }
        _lastResult.value = order
    }

    fun ensurePaymentOperationId(): String {
        val current = _pending.value
        val op = current?.paymentOperationId ?: UUID.randomUUID().toString()
        _pending.value = current?.copy(paymentOperationId = op)
            ?: PendingOrderOperation(
                orderId = current?.orderId ?: "",
                createOperationId = current?.createOperationId ?: UUID.randomUUID().toString(),
                paymentOperationId = op,
                createdOrder = current?.createdOrder,
            )
        return op
    }

    fun markPaymentUnknown() {
        _pending.update { it?.copy(unknownPaymentResult = true) }
    }

    fun markPaymentSuccess(order: OrderSummary) {
        _pending.update {
            it?.copy(createdOrder = order, unknownPaymentResult = false)
        }
        _lastResult.value = order
        _cart.value = CartCalculator.clear()
        _pending.value = null
    }

    fun resetForNewOrder() {
        clearCart()
        _lastResult.value = null
    }
}
