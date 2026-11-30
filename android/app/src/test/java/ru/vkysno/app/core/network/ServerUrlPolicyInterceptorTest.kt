package ru.vkysno.app.core.network

import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class ServerUrlPolicyInterceptorTest {

    private fun client() = OkHttpClient.Builder()
        .addInterceptor(ServerUrlPolicyInterceptor())
        .followRedirects(false)
        .build()

    @Test
    fun `blocks public http before request is sent`() {
        val error = assertThrows(IOException::class.java) {
            client().newCall(
                Request.Builder().url("http://8.8.8.8:8000/api/health/").get().build(),
            ).execute()
        }
        assertTrue(error.message!!.contains("HTTP"))
    }

    @Test
    fun `blocks http domain names before request is sent`() {
        assertThrows(IOException::class.java) {
            client().newCall(
                Request.Builder().url("http://example.com/api/health/").get().build(),
            ).execute()
        }
    }

    @Test
    fun `blocks unspecified ipv4 over http`() {
        assertThrows(IOException::class.java) {
            client().newCall(
                Request.Builder().url("http://0.0.0.0:8000/api/health/").get().build(),
            ).execute()
        }
    }

    @Test
    fun `blocks unspecified ipv6 over http`() {
        assertThrows(IOException::class.java) {
            client().newCall(
                Request.Builder().url("http://[::]:8000/api/health/").get().build(),
            ).execute()
        }
    }
}
