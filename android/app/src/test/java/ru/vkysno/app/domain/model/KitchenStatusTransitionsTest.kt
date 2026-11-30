package ru.vkysno.app.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KitchenStatusTransitionsTest {

    @Test
    fun `splits board by status and excludes cancelled from active`() {
        val board = KitchenBoard(
            stationCode = "HOT",
            items = listOf(
                item("1", KitchenItemStatus.NEW),
                item("2", KitchenItemStatus.PREPARING),
                item("3", KitchenItemStatus.READY),
                item("4", KitchenItemStatus.CANCELLED),
            ),
        )
        assertEquals(listOf("1"), board.newItems.map { it.id })
        assertEquals(listOf("2"), board.preparingItems.map { it.id })
        assertEquals(listOf("3"), board.readyItems.map { it.id })
        assertEquals(listOf("4"), board.cancelledItems.map { it.id })
        assertFalse(board.newItems.any { it.status == KitchenItemStatus.CANCELLED })
        assertFalse(board.preparingItems.any { it.status == KitchenItemStatus.CANCELLED })
        assertFalse(board.readyItems.any { it.status == KitchenItemStatus.CANCELLED })
    }

    @Test
    fun `allowed transitions`() {
        assertTrue(KitchenStatusTransitions.canTransition(KitchenItemStatus.NEW, KitchenItemStatus.PREPARING))
        assertTrue(KitchenStatusTransitions.canTransition(KitchenItemStatus.NEW, KitchenItemStatus.CANCELLED))
        assertTrue(KitchenStatusTransitions.canTransition(KitchenItemStatus.PREPARING, KitchenItemStatus.READY))
        assertTrue(KitchenStatusTransitions.canTransition(KitchenItemStatus.PREPARING, KitchenItemStatus.CANCELLED))
        assertFalse(KitchenStatusTransitions.canTransition(KitchenItemStatus.READY, KitchenItemStatus.PREPARING))
        assertFalse(KitchenStatusTransitions.canTransition(KitchenItemStatus.CANCELLED, KitchenItemStatus.NEW))
        assertFalse(KitchenStatusTransitions.canTransition(KitchenItemStatus.NEW, KitchenItemStatus.READY))
    }

    private fun item(id: String, status: KitchenItemStatus) = KitchenItem(
        id = id,
        orderItemId = "oi-$id",
        orderId = "o",
        orderNumber = 1,
        productName = "Soup",
        quantity = 1,
        comment = "",
        status = status,
        stationCode = "HOT",
        createdAt = "2026-11-30T12:00:00Z",
    )
}
