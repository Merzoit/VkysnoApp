package ru.vkysno.app.feature.operator

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import ru.vkysno.app.domain.model.CartLine
import ru.vkysno.app.domain.model.CartSnapshot
import ru.vkysno.app.domain.model.MenuProduct
import ru.vkysno.app.domain.model.OrderSummary
import ru.vkysno.app.domain.model.PendingOrderOperation
import ru.vkysno.app.domain.operator.CartCalculator
import java.time.Instant
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * In-memory operator cart and pending create/payment operation state.
 * Durable truth lives in Room (LocalOrder + Outbox); use [OperatorSessionRestorer]
 * after process death. Create/payment go through use cases → Outbox → SyncEngine.
 */
@Singleton
class OperatorSession @Inject constructor() {
    private val _cart = MutableStateFlow(CartSnapshot())
    val cart: StateFlow<CartSnapshot> = _cart.asStateFlow()

    private val _pending = MutableStateFlow<PendingOrderOperation?>(null)
    val pending: StateFlow<PendingOrderOperation?> = _pending.asStateFlow()

    private val _lastResult = MutableStateFlow<OrderSummary?>(null)
    val lastResult: StateFlow<OrderSummary?> = _lastResult.asStateFlow()

    /** Cart mutations blocked once a create/payment operation is in progress. */
    fun isCartLocked(): Boolean = _pending.value != null

    fun canEditPaymentFields(): Boolean {
        val pending = _pending.value ?: return true
        return !pending.isPaymentStarted
    }

    fun addProduct(product: MenuProduct): Boolean {
        if (isCartLocked()) return false
        _cart.update { CartCalculator.addProduct(it, product) }
        return true
    }

    fun increase(productId: String): Boolean {
        if (isCartLocked()) return false
        _cart.update { CartCalculator.increase(it, productId) }
        return true
    }

    fun decrease(productId: String): Boolean {
        if (isCartLocked()) return false
        _cart.update { CartCalculator.decrease(it, productId) }
        return true
    }

    fun remove(productId: String): Boolean {
        if (isCartLocked()) return false
        _cart.update { CartCalculator.remove(it, productId) }
        return true
    }

    fun clearCart() {
        if (isCartLocked()) return
        _cart.value = CartCalculator.clear()
    }

    /**
     * Freezes cart + create ids + client_created_at on first call.
     * Retries reuse the same immutable operation.
     * Returns null if cart is empty and no operation is already open.
     */
    fun beginCheckoutIfNeeded(): PendingOrderOperation? {
        val existing = _pending.value
        if (existing != null) {
            return existing
        }
        val cart = _cart.value
        if (cart.isEmpty) return null
        val frozen = freezeCart(cart)
        val created = PendingOrderOperation(
            orderId = UUID.randomUUID().toString(),
            createOperationId = UUID.randomUUID().toString(),
            clientCreatedAt = Instant.now().toString(),
            frozenCart = frozen,
            previewTotalKopecks = frozen.totalKopecks,
        )
        _pending.value = created
        return created
    }

    /** Restore durable pending op after reboot — never mint new UUIDs. */
    fun restorePending(operation: PendingOrderOperation) {
        if (_pending.value != null) return
        _pending.value = operation
    }

    fun restoreCart(cart: CartSnapshot) {
        if (_pending.value != null && _cart.value.isEmpty) {
            _cart.value = freezeCart(cart)
        }
    }

    fun markCreateUnknown() {
        _pending.update {
            it?.copy(
                unknownCreateResult = true,
                awaitingSync = false,
                createIdempotencyConflict = false,
            )
        }
    }

    fun markCreateIdempotencyConflict() {
        _pending.update {
            it?.copy(createIdempotencyConflict = true, unknownCreateResult = false)
        }
    }

    /**
     * Final create failure: drop pending operation, keep cart contents, unlock editing.
     * Next beginCheckoutIfNeeded() mints new UUIDs and timestamps.
     */
    fun abortCreateKeepCart() {
        val pending = _pending.value ?: return
        if (pending.createdOrder != null) return
        _cart.value = freezeCart(pending.frozenCart)
        _pending.value = null
    }

    fun markCreateSuccess(order: OrderSummary) {
        _pending.update { current ->
            current?.copy(
                orderId = order.id,
                createdOrder = order,
                awaitingSync = false,
                createConflict = false,
                unknownCreateResult = false,
                createIdempotencyConflict = false,
            )
        }
        _lastResult.value = order
    }

    /**
     * Local Room+Outbox commit succeeded; server ack not yet available.
     * Enables UI "order created / awaiting sync" without unlocking payment.
     */
    fun markLocalCreateAwaitingSync(orderId: String, previewTotalKopecks: Long) {
        _pending.update { current ->
            current?.copy(
                orderId = orderId,
                previewTotalKopecks = previewTotalKopecks,
                awaitingSync = true,
                createConflict = false,
                createdOrder = null,
                unknownCreateResult = false,
                createIdempotencyConflict = false,
            )
        }
    }

    fun markLocalCreateConflict(messageHint: String? = null) {
        _pending.update { current ->
            current?.copy(
                awaitingSync = false,
                createConflict = true,
                createdOrder = null,
                unknownCreateResult = false,
                createIdempotencyConflict = messageHint?.contains("IDEMPOTENCY") == true,
            )
        }
    }

    /**
     * Freezes payment_operation_id, paid_at, method and reference on first call.
     * Subsequent calls return the same frozen payment request (ignoring new inputs).
     */
    fun beginPaymentIfNeeded(
        paymentMethod: String,
        paymentReference: String,
    ): PendingOrderOperation? {
        val current = _pending.value ?: return null
        if (current.createdOrder == null) return null
        if (current.isPaymentStarted) {
            return current
        }
        val started = current.copy(
            paymentOperationId = UUID.randomUUID().toString(),
            paidAt = Instant.now().toString(),
            paymentMethod = paymentMethod,
            paymentReference = paymentReference,
            paymentIdempotencyConflict = false,
            awaitingPaymentSync = false,
            unknownPaymentResult = false,
        )
        _pending.value = started
        return started
    }

    fun markPaymentUnknown() {
        _pending.update {
            it?.copy(
                unknownPaymentResult = true,
                awaitingPaymentSync = false,
                paymentIdempotencyConflict = false,
            )
        }
    }

    fun markPaymentAwaitingSync() {
        _pending.update {
            it?.copy(
                awaitingPaymentSync = true,
                unknownPaymentResult = false,
                paymentIdempotencyConflict = false,
            )
        }
    }

    fun markPaymentIdempotencyConflict() {
        _pending.update {
            it?.copy(
                paymentIdempotencyConflict = true,
                unknownPaymentResult = false,
                awaitingPaymentSync = false,
            )
        }
    }

    /**
     * Final payment failure: clear frozen payment draft, keep created OrderSummary.
     * Next beginPaymentIfNeeded() mints new payment_operation_id and paid_at.
     */
    fun clearPaymentDraft() {
        _pending.update { current ->
            if (current?.createdOrder == null) return@update current
            current.copy(
                paymentOperationId = null,
                paidAt = null,
                paymentMethod = null,
                paymentReference = null,
                unknownPaymentResult = false,
                paymentIdempotencyConflict = false,
                awaitingPaymentSync = false,
            )
        }
    }

    fun markPaymentSuccess(order: OrderSummary) {
        _lastResult.value = order
        _cart.value = CartCalculator.clear()
        _pending.value = null
    }

    fun resetForNewOrder() {
        _pending.value = null
        _cart.value = CartCalculator.clear()
        _lastResult.value = null
    }

    private fun freezeCart(cart: CartSnapshot): CartSnapshot {
        return CartSnapshot(
            lines = cart.lines.map { line ->
                CartLine(
                    productId = line.productId,
                    productName = line.productName,
                    unitPriceKopecks = line.unitPriceKopecks,
                    kitchenStationCode = line.kitchenStationCode,
                    menuVersion = line.menuVersion,
                    quantity = line.quantity,
                    itemId = line.itemId,
                )
            },
        )
    }
}
