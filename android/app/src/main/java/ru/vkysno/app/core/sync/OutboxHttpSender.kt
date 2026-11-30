package ru.vkysno.app.core.sync

import com.squareup.moshi.Moshi
import kotlinx.coroutines.CancellationException
import retrofit2.Response
import ru.vkysno.app.core.database.OutboxOperationEntity
import ru.vkysno.app.core.database.OutboxOperationType
import ru.vkysno.app.data.remote.NetworkErrorMapper
import ru.vkysno.app.data.remote.VkysnoApi
import ru.vkysno.app.data.remote.dto.ConfirmPaymentRequestDto
import ru.vkysno.app.data.remote.dto.CreateOrderRequestDto
import ru.vkysno.app.data.remote.dto.KitchenItemDto
import ru.vkysno.app.data.remote.dto.KitchenStatusUpdateRequestDto
import ru.vkysno.app.data.remote.dto.OrderDto
import ru.vkysno.app.domain.model.AppError
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Sends a claimed Outbox row using the frozen [OutboxOperationEntity.payload].
 * Never rebuilds the request from UI / menu / local_order.
 */
@Singleton
class OutboxHttpSender @Inject constructor(
    private val api: VkysnoApi,
    private val moshi: Moshi,
    private val errorMapper: NetworkErrorMapper,
) {
    private val createAdapter by lazy { moshi.adapter(CreateOrderRequestDto::class.java) }
    private val paymentAdapter by lazy { moshi.adapter(ConfirmPaymentRequestDto::class.java) }
    private val kitchenAdapter by lazy { moshi.adapter(KitchenStatusUpdateRequestDto::class.java) }
    private val orderAdapter by lazy { moshi.adapter(OrderDto::class.java) }
    private val kitchenItemAdapter by lazy { moshi.adapter(KitchenItemDto::class.java) }

    data class HttpAttempt(
        val disposition: OutboxSendDisposition,
        val orderDto: OrderDto? = null,
        val kitchenItemDto: KitchenItemDto? = null,
    )

    suspend fun send(
        op: OutboxOperationEntity,
        nowEpochMs: Long,
    ): HttpAttempt {
        return try {
            when (op.operationType) {
                OutboxOperationType.ORDER_CREATE -> sendCreate(op, nowEpochMs)
                OutboxOperationType.ORDER_CONFIRM_PAYMENT -> sendPayment(op, nowEpochMs)
                OutboxOperationType.KITCHEN_ITEM_STATUS -> sendKitchen(op, nowEpochMs)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            HttpAttempt(
                OutboxErrorClassifier.classify(
                    type = op.operationType,
                    error = errorMapper.fromThrowable(e),
                    priorRetryCount = op.retryCount,
                    nowEpochMs = nowEpochMs,
                ),
            )
        }
    }

    private suspend fun sendCreate(op: OutboxOperationEntity, now: Long): HttpAttempt {
        val body = createAdapter.fromJson(op.payload)
            ?: return HttpAttempt(
                OutboxSendDisposition.FailedFinal("PAYLOAD_DECODE: CreateOrderRequestDto"),
            )
        val response = api.createOrder(body)
        return mapOrderResponse(op, response, now)
    }

    private suspend fun sendPayment(op: OutboxOperationEntity, now: Long): HttpAttempt {
        val body = paymentAdapter.fromJson(op.payload)
            ?: return HttpAttempt(
                OutboxSendDisposition.FailedFinal("PAYLOAD_DECODE: ConfirmPaymentRequestDto"),
            )
        val response = api.confirmPayment(op.entityId, body)
        return mapOrderResponse(op, response, now)
    }

    private suspend fun sendKitchen(op: OutboxOperationEntity, now: Long): HttpAttempt {
        val body = kitchenAdapter.fromJson(op.payload)
            ?: return HttpAttempt(
                OutboxSendDisposition.FailedFinal("PAYLOAD_DECODE: KitchenStatusUpdateRequestDto"),
            )
        val response = api.updateKitchenItemStatus(op.entityId, body)
        if (!response.isSuccessful) {
            return HttpAttempt(mapError(op, response, now))
        }
        val dto = response.body()
        if (dto == null) {
            return HttpAttempt(
                OutboxSendDisposition.UnknownResult(
                    retryCount = op.retryCount + 1,
                    nextRetryAtEpochMs = SyncBackoff.nextRetryAtEpochMs(now, op.retryCount + 1),
                    lastError = "EMPTY_BODY: kitchen status 2xx without body",
                ),
            )
        }
        return HttpAttempt(
            disposition = OutboxSendDisposition.Confirmed(kitchenItemAdapter.toJson(dto)),
            kitchenItemDto = dto,
        )
    }

    private fun mapOrderResponse(
        op: OutboxOperationEntity,
        response: Response<OrderDto>,
        now: Long,
    ): HttpAttempt {
        if (!response.isSuccessful) {
            return HttpAttempt(mapError(op, response, now))
        }
        val dto = response.body()
        if (dto == null) {
            return HttpAttempt(
                OutboxSendDisposition.UnknownResult(
                    retryCount = op.retryCount + 1,
                    nextRetryAtEpochMs = SyncBackoff.nextRetryAtEpochMs(now, op.retryCount + 1),
                    lastError = "EMPTY_BODY: order 2xx without body",
                ),
            )
        }
        return HttpAttempt(
            disposition = OutboxSendDisposition.Confirmed(orderAdapter.toJson(dto)),
            orderDto = dto,
        )
    }

    private fun <T> mapError(
        op: OutboxOperationEntity,
        response: Response<T>,
        now: Long,
    ): OutboxSendDisposition {
        val error = errorMapper.fromHttp(response.code(), response.errorBody())
        val retryAfter = parseRetryAfterSeconds(response.headers()["Retry-After"])
        return OutboxErrorClassifier.classify(
            type = op.operationType,
            error = error,
            priorRetryCount = op.retryCount,
            nowEpochMs = now,
            retryAfterSeconds = retryAfter,
        )
    }

    private fun parseRetryAfterSeconds(raw: String?): Long? {
        if (raw.isNullOrBlank()) return null
        return raw.trim().toLongOrNull()?.coerceAtLeast(0L)
    }
}
