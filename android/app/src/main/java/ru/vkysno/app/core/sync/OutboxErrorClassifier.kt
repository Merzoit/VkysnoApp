package ru.vkysno.app.core.sync

import ru.vkysno.app.core.database.OutboxOperationType
import ru.vkysno.app.domain.model.AppError

/**
 * Maps [AppError] + HTTP metadata to an Outbox disposition.
 * Domain codes come from backend apps.orders / apps.kitchen exceptions.
 */
object OutboxErrorClassifier {

    private val createPriceConflicts = setOf("PRICE_CONFLICT", "MENU_VERSION_STALE")

    fun classify(
        type: OutboxOperationType,
        error: AppError,
        priorRetryCount: Int,
        nowEpochMs: Long,
        retryAfterSeconds: Long? = null,
    ): OutboxSendDisposition {
        val nextRetryCount = priorRetryCount + 1
        val nextAt = SyncBackoff.nextRetryAtEpochMs(nowEpochMs, nextRetryCount, retryAfterSeconds)
        val detail = error.toUserMessage()

        return when (error) {
            AppError.Unauthorized -> OutboxSendDisposition.AuthBlocked(
                retryCount = nextRetryCount,
                nextRetryAtEpochMs = nextAt.coerceAtLeast(nowEpochMs + SyncBackoff.MAX_DELAY_MS),
                lastError = "HTTP_AUTH: $detail",
            )

            AppError.RateLimited -> OutboxSendDisposition.RetryWait(
                retryCount = nextRetryCount,
                nextRetryAtEpochMs = nextAt,
                lastError = "HTTP_429: $detail",
            )

            AppError.Timeout, AppError.ServerUnreachable -> OutboxSendDisposition.UnknownResult(
                retryCount = nextRetryCount,
                nextRetryAtEpochMs = nextAt,
                lastError = "TRANSPORT: $detail",
            )

            is AppError.Network -> OutboxSendDisposition.UnknownResult(
                retryCount = nextRetryCount,
                nextRetryAtEpochMs = nextAt,
                lastError = "NETWORK: $detail",
            )

            is AppError.Server -> when {
                error.httpCode in 500..599 -> OutboxSendDisposition.RetryWait(
                    retryCount = nextRetryCount,
                    nextRetryAtEpochMs = nextAt,
                    lastError = "HTTP_${error.httpCode}: $detail",
                )
                else -> OutboxSendDisposition.FailedFinal(
                    lastError = "HTTP_${error.httpCode}: $detail",
                )
            }

            is AppError.Conflict -> classifyConflict(type, error, detail)

            is AppError.Validation -> OutboxSendDisposition.FailedFinal(
                lastError = "VALIDATION:${error.code ?: ""}: $detail",
            )

            is AppError.Unknown -> OutboxSendDisposition.UnknownResult(
                retryCount = nextRetryCount,
                nextRetryAtEpochMs = nextAt,
                lastError = "UNKNOWN: $detail",
            )

            else -> OutboxSendDisposition.UnknownResult(
                retryCount = nextRetryCount,
                nextRetryAtEpochMs = nextAt,
                lastError = "OTHER: $detail",
            )
        }
    }

    private fun classifyConflict(
        type: OutboxOperationType,
        error: AppError.Conflict,
        detail: String,
    ): OutboxSendDisposition {
        val code = error.code
        return when (type) {
            OutboxOperationType.CUSTOMER_REGISTER -> OutboxSendDisposition.Conflict("CUSTOMER_CONFLICT")
            OutboxOperationType.ORDER_CREATE -> when (code) {
                in createPriceConflicts -> OutboxSendDisposition.Conflict(
                    lastError = "$code: $detail",
                )
                "IDEMPOTENCY_CONFLICT" -> OutboxSendDisposition.Conflict(
                    lastError = "IDEMPOTENCY_CONFLICT: $detail",
                )
                else -> OutboxSendDisposition.Conflict(lastError = "$code: $detail")
            }

            OutboxOperationType.ORDER_CONFIRM_PAYMENT -> when (code) {
                "IDEMPOTENCY_CONFLICT" -> OutboxSendDisposition.Conflict(
                    lastError = "IDEMPOTENCY_CONFLICT: $detail",
                )
                "ORDER_STATE_ERROR" -> OutboxSendDisposition.FailedFinal(
                    lastError = "ORDER_STATE_ERROR: $detail",
                )
                else -> OutboxSendDisposition.Conflict(lastError = "$code: $detail")
            }

            OutboxOperationType.KITCHEN_ITEM_STATUS -> when (code) {
                "IDEMPOTENCY_CONFLICT" -> OutboxSendDisposition.Conflict(
                    lastError = "IDEMPOTENCY_CONFLICT: $detail",
                )
                "ORDER_STATE_ERROR" -> OutboxSendDisposition.Conflict(
                    lastError = "ORDER_STATE_ERROR: $detail",
                )
                else -> OutboxSendDisposition.Conflict(lastError = "$code: $detail")
            }
        }
    }
}
