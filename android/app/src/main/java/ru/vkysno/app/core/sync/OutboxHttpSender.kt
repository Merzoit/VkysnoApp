package ru.vkysno.app.core.sync

import com.squareup.moshi.Moshi
import kotlinx.coroutines.CancellationException
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import retrofit2.Response
import ru.vkysno.app.core.database.OutboxOperationEntity
import ru.vkysno.app.core.database.OutboxOperationType
import ru.vkysno.app.core.database.OutboxTargetKind
import ru.vkysno.app.core.security.CustomerSecrets
import ru.vkysno.app.data.remote.NetworkErrorMapper
import ru.vkysno.app.data.remote.VkysnoApi
import ru.vkysno.app.data.remote.dto.ConfirmPaymentRequestDto
import ru.vkysno.app.data.remote.dto.CreateOrderRequestDto
import ru.vkysno.app.data.remote.dto.KitchenItemDto
import ru.vkysno.app.data.remote.dto.KitchenStatusUpdateRequestDto
import ru.vkysno.app.data.remote.dto.OrderDto
import ru.vkysno.app.data.remote.dto.CustomerErrorEnvelope
import ru.vkysno.app.data.remote.dto.CustomerRegistrationDto
import ru.vkysno.app.data.remote.dto.CustomerSyncDto
import java.util.UUID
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
    private val customerSecrets: CustomerSecrets = CustomerSecrets(),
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
        val customer: CustomerSyncDto? = null,
        val matchId: String? = null,
        val replacementQr: String? = null,
    )

    suspend fun send(
        op: OutboxOperationEntity,
        nowEpochMs: Long,
    ): HttpAttempt {
        return try {
            when (op.operationType) {
                OutboxOperationType.CUSTOMER_REGISTER -> sendCustomer(op, nowEpochMs)
                OutboxOperationType.ORDER_CREATE -> sendCreate(op, nowEpochMs)
                OutboxOperationType.ORDER_CONFIRM_PAYMENT -> sendPayment(op, nowEpochMs)
                OutboxOperationType.KITCHEN_ITEM_STATUS -> sendKitchen(op, nowEpochMs)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (op.operationType == OutboxOperationType.CUSTOMER_REGISTER) {
                return HttpAttempt(customerUnknown(op, nowEpochMs))
            }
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

    private suspend fun sendCustomer(op: OutboxOperationEntity, now: Long): HttpAttempt {
        val plaintext = try {
            customerSecrets.open(op.payload)
        } catch (_: Exception) {
            return HttpAttempt(OutboxSendDisposition.FailedFinal("CUSTOMER_PAYLOAD_UNAVAILABLE"))
        }
        val adapter = moshi.adapter(CustomerRegistrationDto::class.java)
        val request = decodePayload(plaintext, adapter, "CustomerRegistrationDto")
        if (request?.operationId != op.operationId || request.payload.localId != op.entityId ||
            request.type != "REGISTER" || !CustomerSecrets.validQr(request.payload.qrToken) ||
            OutboxPayloadHasher.sha256Hex(plaintext) != op.payloadHash
        ) {
            return HttpAttempt(OutboxSendDisposition.FailedFinal("CUSTOMER_PAYLOAD_INTEGRITY"))
        }
        val response = api.syncCustomer(plaintext.toRequestBody("application/json".toMediaType()))
        val code = response.code()
        if (!response.isSuccessful) {
            val retryCount = op.retryCount + 1
            val nextAt = SyncBackoff.nextRetryAtEpochMs(now, retryCount, parseRetryAfterSeconds(response.headers()["Retry-After"]))
            return when {
                code == 409 -> {
                    val body = response.errorBody()?.use {
                        decodePayload(it.string(), moshi.adapter(CustomerErrorEnvelope::class.java), "CustomerError")
                    }?.error
                    val matchId = body?.details?.matchId
                    if (body?.code == "CUSTOMER_MATCH_REQUIRED" && body.details?.status == "PENDING" &&
                        matchId != null && isUuid(matchId)
                    ) {
                        HttpAttempt(OutboxSendDisposition.Confirmed("{}"), matchId = matchId)
                    } else {
                        val safeCode = body?.code?.takeIf {
                            it in setOf("QR_TOKEN_CONFLICT", "IDEMPOTENCY_CONFLICT", "LOCAL_ID_CONFLICT")
                        } ?: "CUSTOMER_CONFLICT"
                        HttpAttempt(OutboxSendDisposition.Conflict(safeCode))
                    }
                }
                code == 401 || code == 403 -> HttpAttempt(OutboxSendDisposition.AuthBlocked(
                    retryCount, nextAt.coerceAtLeast(now + SyncBackoff.MAX_DELAY_MS), "CUSTOMER_AUTH",
                ))
                code == 408 -> HttpAttempt(customerUnknown(op, now))
                code == 429 || code in 500..599 -> HttpAttempt(
                    OutboxSendDisposition.RetryWait(retryCount, nextAt, "CUSTOMER_HTTP_$code"),
                )
                else -> HttpAttempt(OutboxSendDisposition.FailedFinal("CUSTOMER_HTTP_$code"))
            }
        }
        val customer = response.body()?.takeIf {
            isUuid(it.id) && it.status in setOf("ACTIVE", "BLOCKED", "PENDING_DELETION", "DELETED")
        } ?: return HttpAttempt(customerUnknown(op, now))
        val replacement = if (customer.status == "ACTIVE" && !customer.qrValid) {
            try {
                val canonical = api.customerQr(op.entityId).body()
                canonical?.takeIf { it.id == customer.id && CustomerSecrets.validQr(it.qrToken) }
                    ?.let { customerSecrets.sealQr(op.entityId, it.qrToken) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        } else null
        return HttpAttempt(OutboxSendDisposition.Confirmed("{}"), customer = customer, replacementQr = replacement)
    }

    private fun customerUnknown(op: OutboxOperationEntity, now: Long) = OutboxSendDisposition.UnknownResult(
        op.retryCount + 1, SyncBackoff.nextRetryAtEpochMs(now, op.retryCount + 1), "CUSTOMER_RESULT_UNKNOWN",
    )

    private fun isUuid(value: String): Boolean =
        runCatching { UUID.fromString(value).toString() == value }.getOrDefault(false)

    private suspend fun sendCreate(op: OutboxOperationEntity, now: Long): HttpAttempt {
        val body = decodePayload(op.payload, createAdapter, "CreateOrderRequestDto")
            ?: return HttpAttempt(
                OutboxSendDisposition.FailedFinal("PAYLOAD_DECODE: CreateOrderRequestDto"),
            )
        mismatchOrNull(op.operationId, body.operationId)?.let { return HttpAttempt(it) }
        hashMismatchOrNull(op)?.let { return HttpAttempt(it) }
        val response = api.createOrder(body)
        return mapOrderResponse(op, response, now)
    }

    private suspend fun sendPayment(op: OutboxOperationEntity, now: Long): HttpAttempt {
        val body = decodePayload(op.payload, paymentAdapter, "ConfirmPaymentRequestDto")
            ?: return HttpAttempt(
                OutboxSendDisposition.FailedFinal("PAYLOAD_DECODE: ConfirmPaymentRequestDto"),
            )
        mismatchOrNull(op.operationId, body.operationId)?.let { return HttpAttempt(it) }
        hashMismatchOrNull(op)?.let { return HttpAttempt(it) }
        val response = api.confirmPayment(op.entityId, body)
        return mapOrderResponse(op, response, now)
    }

    private suspend fun sendKitchen(op: OutboxOperationEntity, now: Long): HttpAttempt {
        val body = decodePayload(op.payload, kitchenAdapter, "KitchenStatusUpdateRequestDto")
            ?: return HttpAttempt(
                OutboxSendDisposition.FailedFinal("PAYLOAD_DECODE: KitchenStatusUpdateRequestDto"),
            )
        mismatchOrNull(op.operationId, body.operationId)?.let { return HttpAttempt(it) }
        hashMismatchOrNull(op)?.let { return HttpAttempt(it) }
        // Endpoint selection by explicit targetKind — never by UUID heuristics.
        val response = when (op.targetKind) {
            OutboxTargetKind.KITCHEN_TASK -> api.updateKitchenTaskStatus(op.entityId, body)
            OutboxTargetKind.LEGACY_ITEM -> api.updateKitchenItemStatus(op.entityId, body)
        }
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

    private fun mismatchOrNull(
        outboxOperationId: String,
        payloadOperationId: String,
    ): OutboxSendDisposition.FailedFinal? {
        if (payloadOperationId == outboxOperationId) return null
        return OutboxSendDisposition.FailedFinal(
            "PAYLOAD_OPERATION_ID_MISMATCH: outbox=$outboxOperationId payload=$payloadOperationId",
        )
    }

    private fun hashMismatchOrNull(op: OutboxOperationEntity): OutboxSendDisposition.FailedFinal? {
        val actual = OutboxPayloadHasher.sha256Hex(op.payload)
        if (actual == op.payloadHash) return null
        return OutboxSendDisposition.FailedFinal(
            "PAYLOAD_HASH_MISMATCH: expected=${op.payloadHash} actual=$actual",
        )
    }

    private fun <T> decodePayload(
        payload: String,
        adapter: com.squareup.moshi.JsonAdapter<T>,
        @Suppress("UNUSED_PARAMETER") label: String,
    ): T? {
        return try {
            adapter.fromJson(payload)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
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
