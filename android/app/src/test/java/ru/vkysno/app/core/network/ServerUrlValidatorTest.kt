package ru.vkysno.app.core.network

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerUrlValidatorTest {

    @Test
    fun `allows private lan http and normalizes trailing slash`() {
        val result = ServerUrlValidator.validateAndNormalize("192.168.1.10:8000/")
        assertTrue(result.isValid)
        assertEquals("http://192.168.1.10:8000", result.normalizedUrl)
    }

    @Test
    fun `allows 10-dot and 172-16 http`() {
        assertTrue(ServerUrlValidator.validateAndNormalize("http://10.0.0.5:8000").isValid)
        assertTrue(ServerUrlValidator.validateAndNormalize("http://172.16.5.1:8000").isValid)
        assertTrue(ServerUrlValidator.validateAndNormalize("http://172.31.255.1:8000").isValid)
    }

    @Test
    fun `allows loopback http for local development`() {
        assertTrue(ServerUrlValidator.validateAndNormalize("http://127.0.0.1:8000").isValid)
        assertTrue(ServerUrlValidator.validateAndNormalize("http://[::1]:8000").isValid)
    }

    @Test
    fun `rejects unspecified ipv4 and ipv6 over http`() {
        assertFalse(ServerUrlValidator.validateAndNormalize("http://0.0.0.0:8000").isValid)
        assertFalse(ServerUrlValidator.validateAndNormalize("http://[::]:8000").isValid)
        assertNotNull(ServerUrlValidator.denyReasonForRequestUrl("http://0.0.0.0:8000/".toHttpUrl()))
        assertNotNull(ServerUrlValidator.denyReasonForRequestUrl("http://[::]:8000/".toHttpUrl()))
    }

    @Test
    fun `allows ipv6 ula and link-local http`() {
        assertTrue(ServerUrlValidator.validateAndNormalize("http://[fc00::1]:8000").isValid)
        assertTrue(ServerUrlValidator.validateAndNormalize("http://[fd12:3456:789a::1]:8000").isValid)
        assertTrue(ServerUrlValidator.validateAndNormalize("http://[fe80::1]:8000").isValid)
    }

    @Test
    fun `allows https for domains and public ips`() {
        assertTrue(ServerUrlValidator.validateAndNormalize("https://pos.local:443/").isValid)
        assertTrue(ServerUrlValidator.validateAndNormalize("https://8.8.8.8").isValid)
        assertEquals(
            "https://pos.local:443",
            ServerUrlValidator.validateAndNormalize("https://pos.local:443/").normalizedUrl,
        )
    }

    @Test
    fun `rejects public ipv4 over http`() {
        val result = ServerUrlValidator.validateAndNormalize("http://8.8.8.8:8000")
        assertFalse(result.isValid)
        assertNotNull(result.errorMessage)
    }

    @Test
    fun `rejects http domain names`() {
        assertFalse(ServerUrlValidator.validateAndNormalize("http://example.com").isValid)
        assertFalse(ServerUrlValidator.validateAndNormalize("http://mini-pc.local:8000").isValid)
    }

    @Test
    fun `rejects 172 outside private slash-12`() {
        assertFalse(ServerUrlValidator.validateAndNormalize("http://172.32.0.1:8000").isValid)
        assertFalse(ServerUrlValidator.validateAndNormalize("http://172.15.0.1:8000").isValid)
    }

    @Test
    fun `rejects userinfo and percent-encoding tricks`() {
        assertFalse(ServerUrlValidator.validateAndNormalize("http://user:pass@192.168.1.10:8000").isValid)
        assertFalse(ServerUrlValidator.validateAndNormalize("http://192.168.1.10%2e10:8000").isValid)
        assertFalse(ServerUrlValidator.validateAndNormalize("http://127.0.0.1%2e@8.8.8.8").isValid)
    }

    @Test
    fun `rejects non-canonical ipv4 forms over http`() {
        assertFalse(ServerUrlValidator.validateAndNormalize("http://3232235876").isValid)
        assertFalse(ServerUrlValidator.validateAndNormalize("http://015.016.0.1").isValid)
    }

    @Test
    fun `rejects ipv4-mapped public address over http`() {
        assertFalse(
            ServerUrlValidator.validateAndNormalize("http://[::ffff:8.8.8.8]:8000").isValid,
        )
    }

    @Test
    fun `allows ipv4-mapped private address over http`() {
        assertTrue(
            ServerUrlValidator.validateAndNormalize("http://[::ffff:192.168.1.10]:8000").isValid,
        )
    }

    @Test
    fun `rejects empty path query fragment and spaces`() {
        assertFalse(ServerUrlValidator.validateAndNormalize("   ").isValid)
        assertFalse(ServerUrlValidator.validateAndNormalize("http://192.168.1.10:8000/api/").isValid)
        assertFalse(ServerUrlValidator.validateAndNormalize("http://192.168.1.10:8000 /").isValid)
        assertFalse(ServerUrlValidator.validateAndNormalize("http://192.168.1.10:8000?x=1").isValid)
    }

    @Test
    fun `denyReasonForRequestUrl mirrors policy`() {
        assertNull(ServerUrlValidator.denyReasonForRequestUrl("http://192.168.0.5:8000/api/health/".toHttpUrl()))
        assertNotNull(ServerUrlValidator.denyReasonForRequestUrl("http://1.1.1.1/api/health/".toHttpUrl()))
        assertNull(ServerUrlValidator.denyReasonForRequestUrl("https://example.com/api/health/".toHttpUrl()))
    }

    @Test
    fun `join strips double slashes between base and path`() {
        assertEquals(
            "http://192.168.1.10:8000/api/health/",
            ServerUrlValidator.join("http://192.168.1.10:8000/", "/api/health/"),
        )
    }
}
