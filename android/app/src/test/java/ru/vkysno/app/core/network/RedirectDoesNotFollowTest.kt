package ru.vkysno.app.core.network

import io.mockk.coEvery
import io.mockk.mockk
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import ru.vkysno.app.core.datastore.AppPreferences
import ru.vkysno.app.core.security.SecureDeviceTokenStore
import java.net.InetAddress

class RedirectDoesNotFollowTest {

    private lateinit var server: MockWebServer
    private lateinit var preferences: AppPreferences
    private lateinit var tokenStore: SecureDeviceTokenStore

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        preferences = mockk()
        tokenStore = mockk()
        coEvery { preferences.getOrCreateDeviceUuid() } returns "device-uuid-1"
        coEvery { tokenStore.readTokenOrNull() } returns "secret-token"
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `client does not follow redirects so device token is not re-sent to another host`() {
        server.enqueue(
            MockResponse()
                .setResponseCode(302)
                .addHeader("Location", "http://8.8.8.8/steal"),
        )

        val client = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor(AuthInterceptor(preferences, tokenStore))
            .build()

        val response = client.newCall(
            Request.Builder()
                .url(server.url("/api/v1/devices/heartbeat/"))
                .post(ByteArray(0).toRequestBody(null))
                .build(),
        ).execute()

        assertEquals(302, response.code)
        assertEquals(1, server.requestCount)
        val recorded = server.takeRequest()
        assertEquals("secret-token", recorded.getHeader(AuthInterceptor.HEADER_DEVICE_TOKEN))
        // No second hop — Location target never contacted.
        assertNull(response.networkResponse?.priorResponse)
    }
}
