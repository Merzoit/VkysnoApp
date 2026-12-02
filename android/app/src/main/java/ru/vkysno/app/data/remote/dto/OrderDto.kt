package ru.vkysno.app.data.remote.dto

import com.squareup.moshi.Json
import com.squareup.moshi.JsonClass

@JsonClass(generateAdapter = true)
data class CreateOrderRequestDto(
    @Json(name = "operation_id") val operationId: String,
    val id: String,
    @Json(name = "customer_id") val customerId: String? = null,
    val comment: String = "",
    @Json(name = "client_created_at") val clientCreatedAt: String? = null,
    @Json(name = "menu_version") val menuVersion: Int,
    @Json(name = "bonus_to_spend") val bonusToSpend: Int = 0,
    @Json(name = "promotion_ids") val promotionIds: List<String> = emptyList(),
    val items: List<CreateOrderItemDto>,
    @Json(name = "customer_local_id") val customerLocalId: String? = null,
)

@JsonClass(generateAdapter = true)
data class CreateOrderItemDto(
    val id: String,
    @Json(name = "product_id") val productId: String,
    val quantity: Int,
    val comment: String = "",
    @Json(name = "client_snapshot") val clientSnapshot: ClientSnapshotDto,
)

@JsonClass(generateAdapter = true)
data class ClientSnapshotDto(
    @Json(name = "product_name") val productName: String,
    @Json(name = "unit_price") val unitPrice: Long,
    val discount: Long = 0,
    @Json(name = "kitchen_station_code") val kitchenStationCode: String,
    @Json(name = "menu_version") val menuVersion: Int,
)

@JsonClass(generateAdapter = true)
data class ConfirmPaymentRequestDto(
    @Json(name = "operation_id") val operationId: String,
    @Json(name = "payment_method") val paymentMethod: String,
    @Json(name = "payment_reference") val paymentReference: String = "",
    @Json(name = "paid_at") val paidAt: String? = null,
)

@JsonClass(generateAdapter = true)
data class OrderDto(
    val id: String,
    val number: Long,
    val source: String? = null,
    @Json(name = "payment_status") val paymentStatus: String,
    @Json(name = "cooking_status") val cookingStatus: String,
    val subtotal: Long,
    @Json(name = "discount_total") val discountTotal: Long = 0,
    @Json(name = "bonus_spent") val bonusSpent: Long = 0,
    val total: Long,
    val comment: String? = null,
    @Json(name = "payment_method") val paymentMethod: String? = null,
    @Json(name = "payment_reference") val paymentReference: String? = null,
    @Json(name = "paid_at") val paidAt: String? = null,
)

@JsonClass(generateAdapter = true)
data class DomainErrorEnvelopeDto(
    val error: DomainErrorBodyDto? = null,
)

@JsonClass(generateAdapter = true)
data class DomainErrorBodyDto(
    val code: String? = null,
    val message: String? = null,
)
