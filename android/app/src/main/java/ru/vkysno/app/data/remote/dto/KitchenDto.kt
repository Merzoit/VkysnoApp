package ru.vkysno.app.data.remote.dto

import com.squareup.moshi.Json
import com.squareup.moshi.JsonClass

@JsonClass(generateAdapter = true)
data class KitchenOrdersResponseDto(
    val station: String,
    val items: List<KitchenItemDto> = emptyList(),
)

/**
 * Backend [KitchenTask] payload (Stage 7.0+).
 *
 * [id] and [taskId] are the KitchenTask UUID (same value when both present).
 * [orderItemId] is the commercial OrderItem UUID — never interchangeable with task id.
 */
@JsonClass(generateAdapter = true)
data class KitchenItemDto(
    val id: String,
    @Json(name = "task_id") val taskId: String? = null,
    @Json(name = "order_item_id") val orderItemId: String? = null,
    @Json(name = "order_id") val orderId: String,
    @Json(name = "order_number") val orderNumber: Long,
    @Json(name = "product_name") val productName: String,
    val quantity: Int,
    val comment: String = "",
    val status: String,
    @Json(name = "kitchen_station_code") val kitchenStationCode: String? = null,
    @Json(name = "created_at") val createdAt: String,
) {
    /**
     * Explicit `task_id` from JSON only (blank/null → absent).
     * Do not treat [id] as an explicit task_id for legacy identity checks.
     */
    fun explicitTaskId(): String? = taskId?.takeIf { it.isNotBlank() }

    /** Resolved KitchenTask UUID (prefers explicit task_id, else [id]). */
    fun resolvedTaskId(): String = explicitTaskId() ?: id

    /** Resolved OrderItem UUID when the server sent it. */
    fun resolvedOrderItemId(): String? = orderItemId?.takeIf { it.isNotBlank() }
}

@JsonClass(generateAdapter = true)
data class KitchenStatusUpdateRequestDto(
    val status: String,
    @Json(name = "operation_id") val operationId: String,
)
