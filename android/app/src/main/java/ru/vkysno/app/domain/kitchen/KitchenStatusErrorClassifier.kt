package ru.vkysno.app.domain.kitchen

import ru.vkysno.app.domain.model.AppError
import ru.vkysno.app.domain.operator.OperationErrorKind

object KitchenStatusErrorClassifier {

    fun classify(error: AppError): OperationErrorKind = when (error) {
        is AppError.Conflict -> when (error.code) {
            "ORDER_STATE_ERROR" -> OperationErrorKind.FinalFailure
            "IDEMPOTENCY_CONFLICT" -> OperationErrorKind.IdempotencyConflict
            else -> OperationErrorKind.IdempotencyConflict
        }
        is AppError.Validation -> OperationErrorKind.FinalFailure
        is AppError.Unauthorized, AppError.RateLimited, AppError.LoginFailed,
        AppError.KitchenAccessDenied,
        -> OperationErrorKind.FinalFailure
        is AppError.Server -> when {
            error.httpCode in 500..599 -> OperationErrorKind.UnknownOutcome
            // NOT_FOUND / other 4xx — mutation not applied; refresh item.
            else -> OperationErrorKind.FinalFailure
        }
        AppError.Timeout, AppError.ServerUnreachable -> OperationErrorKind.UnknownOutcome
        is AppError.Network -> OperationErrorKind.UnknownOutcome
        is AppError.Unknown -> OperationErrorKind.UnknownOutcome
        else -> OperationErrorKind.UnknownOutcome
    }
}
