package ru.vkysno.app.domain.operator

import org.junit.Assert.assertEquals
import org.junit.Test
import ru.vkysno.app.domain.model.AppError

class CheckoutErrorClassifierTest {

    @Test
    fun `create final failures`() {
        assertEquals(
            OperationErrorKind.FinalFailure,
            CheckoutErrorClassifier.classifyCreate(
                AppError.Conflict("PRICE_CONFLICT", "price"),
            ),
        )
        assertEquals(
            OperationErrorKind.FinalFailure,
            CheckoutErrorClassifier.classifyCreate(
                AppError.Conflict("MENU_VERSION_STALE", "stale"),
            ),
        )
        assertEquals(
            OperationErrorKind.FinalFailure,
            CheckoutErrorClassifier.classifyCreate(
                AppError.Validation("bad", code = "VALIDATION_ERROR"),
            ),
        )
        assertEquals(
            OperationErrorKind.FinalFailure,
            CheckoutErrorClassifier.classifyCreate(
                AppError.Validation("bonus", code = "BONUS_REDEEM_REQUIRED"),
            ),
        )
    }

    @Test
    fun `create unknown and idempotency`() {
        assertEquals(
            OperationErrorKind.UnknownOutcome,
            CheckoutErrorClassifier.classifyCreate(AppError.Server(500, "boom")),
        )
        assertEquals(
            OperationErrorKind.UnknownOutcome,
            CheckoutErrorClassifier.classifyCreate(AppError.Network("down")),
        )
        assertEquals(
            OperationErrorKind.UnknownOutcome,
            CheckoutErrorClassifier.classifyCreate(AppError.Timeout),
        )
        assertEquals(
            OperationErrorKind.IdempotencyConflict,
            CheckoutErrorClassifier.classifyCreate(
                AppError.Conflict("IDEMPOTENCY_CONFLICT", "conflict"),
            ),
        )
    }

    @Test
    fun `payment classification`() {
        assertEquals(
            OperationErrorKind.FinalFailure,
            CheckoutErrorClassifier.classifyPayment(
                AppError.Validation("payment_method is required", code = "VALIDATION_ERROR"),
            ),
        )
        assertEquals(
            OperationErrorKind.FinalFailure,
            CheckoutErrorClassifier.classifyPayment(
                AppError.Conflict("ORDER_STATE_ERROR", "state"),
            ),
        )
        assertEquals(
            OperationErrorKind.FinalFailure,
            CheckoutErrorClassifier.classifyPayment(AppError.Server(404, "missing")),
        )
        assertEquals(
            OperationErrorKind.UnknownOutcome,
            CheckoutErrorClassifier.classifyPayment(AppError.Server(503, "unavailable")),
        )
        assertEquals(
            OperationErrorKind.IdempotencyConflict,
            CheckoutErrorClassifier.classifyPayment(
                AppError.Conflict("IDEMPOTENCY_CONFLICT", "conflict"),
            ),
        )
    }
}
