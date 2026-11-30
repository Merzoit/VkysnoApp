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
    val menuVersion: Int,
    val comment: String,
    val items: List<CreateOrderItemDraft>,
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
)

/** Tracks in-flight create/payment so retries reuse the same operation ids. */
data class PendingOrderOperation(
    val orderId: String,
    val createOperationId: String,
    val paymentOperationId: String?,
    val createdOrder: OrderSummary?,
    val unknownCreateResult: Boolean = false,
    val unknownPaymentResult: Boolean = false,
)
