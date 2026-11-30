package ru.vkysno.app.data.repository

import kotlinx.coroutines.CancellationException
import ru.vkysno.app.data.remote.NetworkErrorMapper
import ru.vkysno.app.data.remote.VkysnoApi
import ru.vkysno.app.data.remote.dto.ClientSnapshotDto
import ru.vkysno.app.data.remote.dto.ConfirmPaymentRequestDto
import ru.vkysno.app.data.remote.dto.CreateOrderItemDto
import ru.vkysno.app.data.remote.dto.CreateOrderRequestDto
import ru.vkysno.app.data.remote.dto.OrderDto
import ru.vkysno.app.domain.model.AppError
import ru.vkysno.app.domain.model.ConfirmPaymentDraft
import ru.vkysno.app.domain.model.CreateOrderDraft
import ru.vkysno.app.domain.model.OrderSummary
import ru.vkysno.app.domain.repository.OrderRepository
import ru.vkysno.app.domain.repository.Result
import java.time.Instant
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class OrderRepositoryImpl @Inject constructor(
    private val api: VkysnoApi,
    private val errorMapper: NetworkErrorMapper,
) : OrderRepository {

    override suspend fun createOrder(draft: CreateOrderDraft): Result<OrderSummary> {
        val body = CreateOrderRequestDto(
            operationId = draft.operationId,
            id = draft.orderId,
            customerId = null,
            comment = draft.comment,
            clientCreatedAt = Instant.now().toString(),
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
        return try {
            val response = api.createOrder(body)
            if (!response.isSuccessful) {
                return Result.Failure(errorMapper.fromHttp(response.code(), response.errorBody()))
            }
            val order = response.body()
                ?: return Result.Failure(AppError.Unknown("Пустой ответ создания заказа"))
            Result.Success(order.toDomain())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.Failure(errorMapper.fromThrowable(e))
        }
    }

    override suspend fun confirmPayment(draft: ConfirmPaymentDraft): Result<OrderSummary> {
        val body = ConfirmPaymentRequestDto(
            operationId = draft.operationId,
            paymentMethod = draft.paymentMethod,
            paymentReference = draft.paymentReference,
            paidAt = Instant.now().toString(),
        )
        return try {
            val response = api.confirmPayment(draft.orderId, body)
            if (!response.isSuccessful) {
                return Result.Failure(errorMapper.fromHttp(response.code(), response.errorBody()))
            }
            val order = response.body()
                ?: return Result.Failure(AppError.Unknown("Пустой ответ подтверждения оплаты"))
            Result.Success(order.toDomain())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.Failure(errorMapper.fromThrowable(e))
        }
    }
}

private fun OrderDto.toDomain() = OrderSummary(
    id = id,
    number = number,
    paymentStatus = paymentStatus,
    cookingStatus = cookingStatus,
    subtotalKopecks = subtotal,
    discountTotalKopecks = discountTotal,
    totalKopecks = total,
    paymentMethod = paymentMethod,
    comment = comment.orEmpty(),
)
