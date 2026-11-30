package ru.vkysno.app.feature.operator

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.vkysno.app.domain.model.OrderSummary

class OperatorSessionTest {

    @Test
    fun `unknown create result keeps same operation ids on retry`() {
        val session = OperatorSession()
        val first = session.beginCheckoutIfNeeded()
        session.markCreateUnknown()
        val second = session.beginCheckoutIfNeeded()
        assertEquals(first.orderId, second.orderId)
        assertEquals(first.createOperationId, second.createOperationId)
        assertTrue(second.unknownCreateResult)
    }

    @Test
    fun `new cart after success gets new ids`() {
        val session = OperatorSession()
        val first = session.beginCheckoutIfNeeded()
        session.markCreateSuccess(
            OrderSummary(
                id = first.orderId,
                number = 1,
                paymentStatus = "UNPAID",
                cookingStatus = "NEW",
                subtotalKopecks = 100,
                discountTotalKopecks = 0,
                totalKopecks = 100,
                paymentMethod = null,
                comment = "",
            ),
        )
        session.markPaymentSuccess(
            OrderSummary(
                id = first.orderId,
                number = 1,
                paymentStatus = "PAID",
                cookingStatus = "NEW",
                subtotalKopecks = 100,
                discountTotalKopecks = 0,
                totalKopecks = 100,
                paymentMethod = "CASH_EXTERNAL",
                comment = "",
            ),
        )
        val next = session.beginCheckoutIfNeeded()
        assertNotEquals(first.createOperationId, next.createOperationId)
        assertNotEquals(first.orderId, next.orderId)
    }
}
