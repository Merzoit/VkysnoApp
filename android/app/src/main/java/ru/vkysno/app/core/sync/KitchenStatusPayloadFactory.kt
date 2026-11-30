package ru.vkysno.app.core.sync

import com.squareup.moshi.Moshi
import ru.vkysno.app.data.remote.dto.KitchenStatusUpdateRequestDto
import ru.vkysno.app.domain.model.KitchenItemStatus
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Exact REST JSON for [OutboxOperationType.KITCHEN_ITEM_STATUS] (kitchen status update).
 * Frozen once at enqueue — never rebuilt from live board state.
 */
@Singleton
class KitchenStatusPayloadFactory @Inject constructor(
    moshi: Moshi,
) {
    private val adapter = moshi.adapter(KitchenStatusUpdateRequestDto::class.java)

    fun toDto(operationId: String, targetStatus: KitchenItemStatus): KitchenStatusUpdateRequestDto =
        KitchenStatusUpdateRequestDto(
            status = targetStatus.name,
            operationId = operationId,
        )

    fun toJson(operationId: String, targetStatus: KitchenItemStatus): String =
        adapter.toJson(toDto(operationId, targetStatus))

    fun fromJson(payload: String): KitchenStatusUpdateRequestDto? = adapter.fromJson(payload)
}
