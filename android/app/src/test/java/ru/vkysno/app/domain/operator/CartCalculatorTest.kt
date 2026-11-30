package ru.vkysno.app.domain.operator

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.vkysno.app.domain.model.CartSnapshot
import ru.vkysno.app.domain.model.MenuProduct

class CartCalculatorTest {

    private fun product(
        id: String = "p1",
        price: Long = 35000,
        available: Boolean = true,
    ) = MenuProduct(
        id = id,
        categoryId = "c1",
        name = "Борщ",
        description = "",
        priceKopecks = price,
        kitchenStationCode = "HOT",
        sortOrder = 1,
        isActive = true,
        isAvailable = available,
        version = 3,
    )

    @Test
    fun `add increase decrease remove and totals`() {
        var cart = CartSnapshot()
        cart = CartCalculator.addProduct(cart, product())
        assertEquals(1, cart.lines.single().quantity)
        assertEquals(35000L, cart.totalKopecks)

        cart = CartCalculator.increase(cart, "p1")
        assertEquals(2, cart.lines.single().quantity)
        assertEquals(70000L, cart.totalKopecks)

        cart = CartCalculator.decrease(cart, "p1")
        assertEquals(1, cart.lines.single().quantity)

        cart = CartCalculator.decrease(cart, "p1")
        assertTrue(cart.isEmpty)

        cart = CartCalculator.addProduct(cart, product())
        cart = CartCalculator.remove(cart, "p1")
        assertTrue(cart.isEmpty)
    }

    @Test
    fun `unavailable product cannot be added`() {
        assertThrows(IllegalArgumentException::class.java) {
            CartCalculator.addProduct(CartSnapshot(), product(available = false))
        }
    }

    @Test
    fun `quantity never goes negative`() {
        var cart = CartCalculator.addProduct(CartSnapshot(), product())
        cart = CartCalculator.decrease(cart, "p1")
        cart = CartCalculator.decrease(cart, "p1")
        assertTrue(cart.isEmpty)
        assertEquals(0L, cart.totalKopecks)
    }
}
