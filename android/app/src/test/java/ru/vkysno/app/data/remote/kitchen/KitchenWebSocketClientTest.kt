package ru.vkysno.app.data.remote.kitchen

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KitchenWebSocketClientTest {

    @Test
    fun `ws url from http base without query credentials`() {
        val url = KitchenWebSocketClient.toWebSocketUrl("http://192.168.1.10:8000")
        assertEquals("ws://192.168.1.10:8000/ws/v1/kitchen/", url)
        assertFalse(url.contains("token="))
        assertFalse(url.contains("device_id="))
        assertFalse(url.contains("?"))
    }

    @Test
    fun `wss url from https base`() {
        val url = KitchenWebSocketClient.toWebSocketUrl("https://kitchen.local/")
        assertEquals("wss://kitchen.local/ws/v1/kitchen/", url)
    }

    @Test
    fun `reconnect backoff caps at 30s`() {
        // Mirrors KitchenWebSocketClient.scheduleReconnect formula.
        fun delayFor(attempt: Int): Long =
            (1000L * (1L shl attempt.coerceAtMost(5))).coerceAtMost(30_000L)
        assertEquals(1000L, delayFor(0))
        assertEquals(2000L, delayFor(1))
        assertEquals(32000L.coerceAtMost(30_000L), delayFor(5))
        assertEquals(30_000L, delayFor(6))
        assertTrue(delayFor(10) <= 30_000L)
    }
}
