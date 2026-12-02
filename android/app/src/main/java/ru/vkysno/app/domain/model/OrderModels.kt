package ru.vkysno.app.domain.model

data class OrderSummary(
    val id: String,
    val number: Long,
    val paymentStatus: String,
    val cookingStatus: String,
    val subtotalKopecks: Long,
    val discountTotalKopecks: Long,
    val totalKopecks: Long,
    val paymentMethod: String?,
    val comment: String,
)

data class CreateOrderDraft(
    val orderId: String,
    val operationId: String,
    val clientCreatedAt: String,
    val menuVersion: Int,
    val comment: String,
    val items: List<CreateOrderItemDraft>,
    val customerLocalId: String? = null,
)

data class CreateOrderItemDraft(
    val itemId: String,
    val productId: String,
    val quantity: Int,
    val comment: String,
    val productName: String,
    val unitPriceKopecks: Long,
    val kitchenStationCode: String,
    val menuVersion: Int,
)

data class ConfirmPaymentDraft(
    val orderId: String,
    val operationId: String,
    val paymentMethod: String,
    val paymentReference: String,
    val paidAt: String,
)

/**
 * In-memory create/payment operation.
 * Timestamps and cart/payment fields are frozen at operation start for idempotent retries.
 */
data class PendingOrderOperation(
    val orderId: String,
    val createOperationId: String,
    val clientCreatedAt: String,
    val frozenCart: CartSnapshot,
    val previewTotalKopecks: Long,
    val createdOrder: OrderSummary? = null,
    /** Local enqueue done; waiting for SyncEngine / server number. */
    val awaitingSync: Boolean = false,
    val createConflict: Boolean = false,
    val unknownCreateResult: Boolean = false,
    val createIdempotencyConflict: Boolean = false,
    val paymentOperationId: String? = null,
    val paidAt: String? = null,
    val paymentMethod: String? = null,
    val paymentReference: String? = null,
    val unknownPaymentResult: Boolean = false,
    val paymentIdempotencyConflict: Boolean = false,
    /** Payment outbox enqueued; waiting for send / ack (distinct from unknown HTTP). */
    val awaitingPaymentSync: Boolean = false,
) {
    val isCreateStarted: Boolean get() = true
    /** Locally committed and/or server-confirmed create. */
    val isOrderCreated: Boolean get() = createdOrder != null || awaitingSync || createConflict
    /** Payment allowed only after server-confirmed create. */
    val isServerCreateConfirmed: Boolean get() = createdOrder != null
    val isPaymentStarted: Boolean get() = paymentOperationId != null
    val totalsMismatch: Boolean
        get() {
            val server = createdOrder?.totalKopecks ?: return false
            return server != previewTotalKopecks
        }

    fun toCreateDraft(comment: String = ""): CreateOrderDraft {
        return CreateOrderDraft(
            orderId = orderId,
            operationId = createOperationId,
            clientCreatedAt = clientCreatedAt,
            menuVersion = frozenCart.menuVersion,
            comment = comment,
            items = frozenCart.lines.map { line ->
                CreateOrderItemDraft(
                    itemId = line.itemId,
                    productId = line.productId,
                    quantity = line.quantity,
                    comment = "",
                    productName = line.productName,
                    unitPriceKopecks = line.unitPriceKopecks,
                    kitchenStationCode = line.kitchenStationCode,
                    menuVersion = line.menuVersion,
                )
            },
        )
    }

    fun toPaymentDraft(): ConfirmPaymentDraft {
        val op = paymentOperationId
            ?: error("payment operation not started")
        val at = paidAt ?: error("paid_at not frozen")
        val method = paymentMethod ?: error("payment_method not frozen")
        return ConfirmPaymentDraft(
            orderId = createdOrder?.id ?: orderId,
            operationId = op,
            paymentMethod = method,
            paymentReference = paymentReference.orEmpty(),
            paidAt = at,
        )
    }
}
