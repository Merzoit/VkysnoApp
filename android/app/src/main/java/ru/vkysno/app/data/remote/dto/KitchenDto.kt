package ru.vkysno.app.data.remote.dto

import com.squareup.moshi.Json
import com.squareup.moshi.JsonClass

@JsonClass(generateAdapter = true)
data class KitchenOrdersResponseDto(
    val station: String,
    val items: List<KitchenItemDto> = emptyList(),
)

@JsonClass(generateAdapter = true)
data class KitchenItemDto(
    val id: String,
    @Json(name = "order_id") val orderId: String,
    @Json(name = "order_number") val orderNumber: Long,
    @Json(name = "product_name") val productName: String,
    val quantity: Int,
    val comment: String = "",
    val status: String,
    @Json(name = "created_at") val createdAt: String,
)

@JsonClass(generateAdapter = true)
data class KitchenStatusUpdateRequestDto(
    val status: String,
    @Json(name = "operation_id") val operationId: String,
)
