package ru.vkysno.app.core.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerUrlValidatorTest {

    @Test
    fun `normalizes trailing slash and adds scheme`() {
        val result = ServerUrlValidator.validateAndNormalize("192.168.1.10:8000/")
        assertTrue(result.isValid)
        assertEquals("http://192.168.1.10:8000", result.normalizedUrl)
    }

    @Test
    fun `accepts https and strips trailing slash`() {
        val result = ServerUrlValidator.validateAndNormalize("https://pos.local:443/")
        assertTrue(result.isValid)
        assertEquals("https://pos.local:443", result.normalizedUrl)
    }

    @Test
    fun `rejects empty input`() {
        val result = ServerUrlValidator.validateAndNormalize("   ")
        assertFalse(result.isValid)
    }

    @Test
    fun `rejects path beyond root`() {
        val result = ServerUrlValidator.validateAndNormalize("http://192.168.1.10:8000/api/")
        assertFalse(result.isValid)
    }

    @Test
    fun `rejects spaces`() {
        val result = ServerUrlValidator.validateAndNormalize("http://192.168.1.10:8000 /")
        assertFalse(result.isValid)
    }

    @Test
    fun `join strips double slashes between base and path`() {
        assertEquals(
            "http://192.168.1.10:8000/api/health/",
            ServerUrlValidator.join("http://192.168.1.10:8000/", "/api/health/"),
        )
    }
}
