package ru.vkysno.app.core.sync

import com.squareup.moshi.Moshi
import ru.vkysno.app.data.remote.dto.ClientSnapshotDto
import ru.vkysno.app.data.remote.dto.CreateOrderItemDto
import ru.vkysno.app.data.remote.dto.CreateOrderRequestDto
import ru.vkysno.app.domain.model.CreateOrderDraft
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Builds the exact REST JSON body for ORDER_CREATE once at enqueue time.
 */
@Singleton
class CreateOrderPayloadFactory @Inject constructor(
    moshi: Moshi,
) {
    private val adapter = moshi.adapter(CreateOrderRequestDto::class.java)

    fun toDto(draft: CreateOrderDraft): CreateOrderRequestDto =
        CreateOrderRequestDto(
            operationId = draft.operationId,
            id = draft.orderId,
            customerId = null,
            customerLocalId = draft.customerLocalId,
            comment = draft.comment,
            clientCreatedAt = draft.clientCreatedAt,
            menuVersion = draft.menuVersion,
            bonusToSpend = 0,
            promotionIds = emptyList(),
            items = draft.items.map { item ->
                CreateOrderItemDto(
                    id = item.itemId,
                    productId = item.productId,
                    quantity = item.quantity,
                    comment = item.comment,
                    clientSnapshot = ClientSnapshotDto(
                        productName = item.productName,
                        unitPrice = item.unitPriceKopecks,
                        discount = 0,
                        kitchenStationCode = item.kitchenStationCode,
                        menuVersion = item.menuVersion,
                    ),
                )
            },
        )

    fun toJson(draft: CreateOrderDraft): String = adapter.toJson(toDto(draft))

    fun fromJson(payload: String): CreateOrderRequestDto? = adapter.fromJson(payload)
}
