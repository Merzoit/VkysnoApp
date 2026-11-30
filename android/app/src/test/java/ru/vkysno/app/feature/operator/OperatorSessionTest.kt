package ru.vkysno.app.feature.operator

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.vkysno.app.domain.model.MenuProduct
import ru.vkysno.app.domain.model.OrderSummary

class OperatorSessionTest {

    private fun product(
        id: String = "p1",
        price: Long = 10000,
        available: Boolean = true,
    ) = MenuProduct(
        id = id,
        categoryId = "c1",
        name = "Test",
        description = "",
        priceKopecks = price,
        kitchenStationCode = "HOT",
        sortOrder = 0,
        isActive = true,
        isAvailable = available,
        version = 3,
    )

    private fun unpaid(orderId: String, total: Long = 10000) = OrderSummary(
        id = orderId,
        number = 1,
        paymentStatus = "UNPAID",
        cookingStatus = "NEW",
        subtotalKopecks = total,
        discountTotalKopecks = 0,
        totalKopecks = total,
        paymentMethod = null,
        comment = "",
    )

    private fun paid(orderId: String, total: Long = 10000) = OrderSummary(
        id = orderId,
        number = 1,
        paymentStatus = "PAID",
        cookingStatus = "NEW",
        subtotalKopecks = total,
        discountTotalKopecks = 0,
        totalKopecks = total,
        paymentMethod = "CASH_EXTERNAL",
        comment = "",
    )

    @Test
    fun `unknown create result keeps same operation ids on retry`() {
        val session = OperatorSession()
        session.addProduct(product())
        val first = session.beginCheckoutIfNeeded()!!
        session.markCreateUnknown()
        val second = session.beginCheckoutIfNeeded()!!
        assertEquals(first.orderId, second.orderId)
        assertEquals(first.createOperationId, second.createOperationId)
        assertEquals(first.clientCreatedAt, second.clientCreatedAt)
        assertTrue(second.unknownCreateResult)
    }

    @Test
    fun `client_created_at frozen at checkout start`() {
        val session = OperatorSession()
        session.addProduct(product())
        val first = session.beginCheckoutIfNeeded()!!
        Thread.sleep(5)
        val second = session.beginCheckoutIfNeeded()!!
        assertEquals(first.clientCreatedAt, second.clientCreatedAt)
    }

    @Test
    fun `cart mutation blocked after checkout starts`() {
        val session = OperatorSession()
        session.addProduct(product())
        session.beginCheckoutIfNeeded()
        assertTrue(session.isCartLocked())
        assertFalse(session.addProduct(product(id = "p2")))
        assertFalse(session.increase("p1"))
        assertFalse(session.decrease("p1"))
        assertFalse(session.remove("p1"))
        assertEquals(1, session.cart.value.lines.size)
    }

    @Test
    fun `retry create uses frozen snapshot not live cart`() {
        val session = OperatorSession()
        session.addProduct(product(price = 15000))
        val pending = session.beginCheckoutIfNeeded()!!
        val draft1 = pending.toCreateDraft()
        // Live cart cannot change; frozen snapshot stays authoritative.
        assertFalse(session.addProduct(product(id = "p2", price = 999)))
        val draft2 = session.beginCheckoutIfNeeded()!!.toCreateDraft()
        assertEquals(draft1, draft2)
        assertEquals(1, draft2.items.size)
        assertEquals(15000L, draft2.items.single().unitPriceKopecks)
        assertEquals(pending.clientCreatedAt, draft2.clientCreatedAt)
        assertEquals(pending.createOperationId, draft2.operationId)
    }

    @Test
    fun `new order gets new ids only after previous payment completed`() {
        val session = OperatorSession()
        session.addProduct(product())
        val first = session.beginCheckoutIfNeeded()!!
        session.markCreateSuccess(unpaid(first.orderId))
        session.beginPaymentIfNeeded("CASH_EXTERNAL", "")
        session.markPaymentSuccess(paid(first.orderId))

        session.addProduct(product())
        val next = session.beginCheckoutIfNeeded()!!
        assertNotEquals(first.createOperationId, next.createOperationId)
        assertNotEquals(first.orderId, next.orderId)
        assertNotNull(next.clientCreatedAt)
    }

    @Test
    fun `payment fields frozen after beginPayment`() {
        val session = OperatorSession()
        session.addProduct(product())
        val checkout = session.beginCheckoutIfNeeded()!!
        session.markCreateSuccess(unpaid(checkout.orderId, total = 10000))

        val first = session.beginPaymentIfNeeded("CASH_EXTERNAL", "ref-1")!!
        Thread.sleep(5)
        val second = session.beginPaymentIfNeeded("CARD_EXTERNAL", "ref-CHANGED")!!

        assertEquals(first.paymentOperationId, second.paymentOperationId)
        assertEquals(first.paidAt, second.paidAt)
        assertEquals("CASH_EXTERNAL", second.paymentMethod)
        assertEquals("ref-1", second.paymentReference)
        assertFalse(session.canEditPaymentFields())

        val draft1 = first.toPaymentDraft()
        val draft2 = second.toPaymentDraft()
        assertEquals(draft1, draft2)
    }

    @Test
    fun `payment operation survives across beginCheckout calls after create`() {
        val session = OperatorSession()
        session.addProduct(product())
        val checkout = session.beginCheckoutIfNeeded()!!
        session.markCreateSuccess(unpaid(checkout.orderId))
        val pay = session.beginPaymentIfNeeded("CASH_EXTERNAL", "x")!!
        session.markPaymentUnknown()

        val again = session.beginCheckoutIfNeeded()!!
        assertEquals(pay.paymentOperationId, again.paymentOperationId)
        assertEquals(pay.paidAt, again.paidAt)
        assertTrue(again.unknownPaymentResult)
        assertNotNull(again.createdOrder)
    }

    @Test
    fun `totals mismatch detected from server total`() {
        val session = OperatorSession()
        session.addProduct(product(price = 10000))
        val checkout = session.beginCheckoutIfNeeded()!!
        assertEquals(10000L, checkout.previewTotalKopecks)
        session.markCreateSuccess(unpaid(checkout.orderId, total = 12000))
        assertTrue(session.pending.value!!.totalsMismatch)
        assertEquals(12000L, session.pending.value!!.createdOrder!!.totalKopecks)
    }

    @Test
    fun `beginPayment requires created order`() {
        val session = OperatorSession()
        session.addProduct(product())
        session.beginCheckoutIfNeeded()
        assertNull(session.beginPaymentIfNeeded("CASH_EXTERNAL", ""))
    }

    @Test
    fun `abortCreateKeepCart unlocks cart and preserves lines`() {
        val session = OperatorSession()
        session.addProduct(product(price = 15000))
        val first = session.beginCheckoutIfNeeded()!!
        assertTrue(session.isCartLocked())
        session.abortCreateKeepCart()
        assertFalse(session.isCartLocked())
        assertNull(session.pending.value)
        assertEquals(1, session.cart.value.lines.size)
        assertEquals(15000L, session.cart.value.totalKopecks)

        val next = session.beginCheckoutIfNeeded()!!
        assertNotEquals(first.createOperationId, next.createOperationId)
        assertNotEquals(first.orderId, next.orderId)
        assertNotNull(next.clientCreatedAt)
    }

    @Test
    fun `clearPaymentDraft keeps created order and allows new payment ids`() {
        val session = OperatorSession()
        session.addProduct(product())
        val checkout = session.beginCheckoutIfNeeded()!!
        session.markCreateSuccess(unpaid(checkout.orderId))
        val pay1 = session.beginPaymentIfNeeded("CASH_EXTERNAL", "ref-1")!!
        session.clearPaymentDraft()

        assertNotNull(session.pending.value?.createdOrder)
        assertNull(session.pending.value?.paymentOperationId)
        assertTrue(session.canEditPaymentFields())

        val pay2 = session.beginPaymentIfNeeded("CARD_EXTERNAL", "ref-2")!!
        assertNotEquals(pay1.paymentOperationId, pay2.paymentOperationId)
        assertEquals("CARD_EXTERNAL", pay2.paymentMethod)
        assertEquals("ref-2", pay2.paymentReference)
    }

    @Test
    fun `idempotency conflict flags do not clear pending`() {
        val session = OperatorSession()
        session.addProduct(product())
        val first = session.beginCheckoutIfNeeded()!!
        session.markCreateIdempotencyConflict()
        assertTrue(session.pending.value!!.createIdempotencyConflict)
        assertEquals(first.createOperationId, session.beginCheckoutIfNeeded()!!.createOperationId)
    }
}
