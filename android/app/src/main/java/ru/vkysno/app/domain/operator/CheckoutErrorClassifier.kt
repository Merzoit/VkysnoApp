package ru.vkysno.app.domain.operator

import ru.vkysno.app.domain.model.AppError

/**
 * Recovery policy for create-order / confirm-payment failures.
 * Based on backend domain codes in apps.orders.exceptions.
 */
enum class OperationErrorKind {
    /** Backend guarantees the mutation did not apply — safe to start a new operation. */
    FinalFailure,

    /** Outcome unknown — retry only with the identical frozen payload. */
    UnknownOutcome,

    /** Same operation_id with a conflicting payload — do not mint a new operation. */
    IdempotencyConflict,
}

object CheckoutErrorClassifier {

    private val createFinalConflictCodes = setOf(
        "PRICE_CONFLICT",
        "MENU_VERSION_STALE",
    )

    private val paymentFinalConflictCodes = setOf(
        "ORDER_STATE_ERROR",
    )

    fun classifyCreate(error: AppError): OperationErrorKind = when (error) {
        is AppError.Conflict -> when (error.code) {
            in createFinalConflictCodes -> OperationErrorKind.FinalFailure
            "IDEMPOTENCY_CONFLICT" -> OperationErrorKind.IdempotencyConflict
            // Unknown 409: do not auto-reset.
            else -> OperationErrorKind.IdempotencyConflict
        }
        is AppError.Validation -> OperationErrorKind.FinalFailure
        is AppError.Unauthorized, AppError.RateLimited, AppError.LoginFailed ->
            OperationErrorKind.FinalFailure
        is AppError.Server -> when {
            error.httpCode in 500..599 -> OperationErrorKind.UnknownOutcome
            else -> OperationErrorKind.FinalFailure
        }
        AppError.Timeout, AppError.ServerUnreachable -> OperationErrorKind.UnknownOutcome
        is AppError.Network -> OperationErrorKind.UnknownOutcome
        is AppError.Unknown -> OperationErrorKind.UnknownOutcome
        else -> OperationErrorKind.UnknownOutcome
    }

    fun classifyPayment(error: AppError): OperationErrorKind = when (error) {
        is AppError.Conflict -> when (error.code) {
            "IDEMPOTENCY_CONFLICT" -> OperationErrorKind.IdempotencyConflict
            in paymentFinalConflictCodes -> OperationErrorKind.FinalFailure
            else -> OperationErrorKind.IdempotencyConflict
        }
        is AppError.Validation -> OperationErrorKind.FinalFailure
        is AppError.Unauthorized, AppError.RateLimited, AppError.LoginFailed ->
            OperationErrorKind.FinalFailure
        is AppError.Server -> when {
            error.httpCode in 500..599 -> OperationErrorKind.UnknownOutcome
            // NOT_FOUND / other 4xx — payment was not confirmed.
            else -> OperationErrorKind.FinalFailure
        }
        AppError.Timeout, AppError.ServerUnreachable -> OperationErrorKind.UnknownOutcome
        is AppError.Network -> OperationErrorKind.UnknownOutcome
        is AppError.Unknown -> OperationErrorKind.UnknownOutcome
        else -> OperationErrorKind.UnknownOutcome
    }

    fun userMessage(kind: OperationErrorKind, error: AppError, phase: Phase): String {
        val detail = error.toUserMessage()
        return when (kind) {
            OperationErrorKind.FinalFailure -> when (phase) {
                Phase.Create ->
                    "Заказ не создан ($detail). Можно обновить меню, исправить корзину и оформить заново."
                Phase.Payment ->
                    "Оплата не подтверждена ($detail). Можно изменить способ оплаты и повторить."
            }
            OperationErrorKind.UnknownOutcome -> when (phase) {
                Phase.Create ->
                    "Результат создания заказа неизвестен. Повторите тот же запрос без смены операции."
                Phase.Payment ->
                    "Результат подтверждения оплаты неизвестен. Повторите тот же запрос."
            }
            OperationErrorKind.IdempotencyConflict ->
                "Конфликт идемпотентности (${(error as? AppError.Conflict)?.code ?: "IDEMPOTENCY_CONFLICT"}): " +
                    "$detail. Операция сохранена. Не создавайте новую операцию — требуется разбирательство."
        }
    }

    enum class Phase { Create, Payment }
}
