package ru.vkysno.app.domain.kitchen

import org.junit.Assert.assertEquals
import org.junit.Test
import ru.vkysno.app.domain.model.AppError
import ru.vkysno.app.domain.operator.OperationErrorKind

class KitchenStatusErrorClassifierTest {

    @Test
    fun `classifies status errors`() {
        assertEquals(
            OperationErrorKind.FinalFailure,
            KitchenStatusErrorClassifier.classify(
                AppError.Conflict("ORDER_STATE_ERROR", "bad transition"),
            ),
        )
        assertEquals(
            OperationErrorKind.IdempotencyConflict,
            KitchenStatusErrorClassifier.classify(
                AppError.Conflict("IDEMPOTENCY_CONFLICT", "conflict"),
            ),
        )
        assertEquals(
            OperationErrorKind.UnknownOutcome,
            KitchenStatusErrorClassifier.classify(AppError.Server(500, "boom")),
        )
        assertEquals(
            OperationErrorKind.UnknownOutcome,
            KitchenStatusErrorClassifier.classify(AppError.Network("down")),
        )
        assertEquals(
            OperationErrorKind.FinalFailure,
            KitchenStatusErrorClassifier.classify(AppError.Server(404, "missing")),
        )
    }
}
