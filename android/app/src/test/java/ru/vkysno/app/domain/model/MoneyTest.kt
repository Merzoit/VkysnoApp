package ru.vkysno.app.domain.model

import org.junit.Assert.assertEquals
import org.junit.Test

class MoneyTest {
    @Test
    fun `formats kopecks as rubles`() {
        assertEquals("350,00 ₽", Money.formatRub(35000))
        assertEquals("0,50 ₽", Money.formatRub(50))
        assertEquals("-1,00 ₽", Money.formatRub(-100))
    }
}
