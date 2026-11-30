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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import ru.vkysno.app.core.datastore.AppPreferences
import ru.vkysno.app.core.security.SecureDeviceTokenStore

class AuthInterceptorTest {

    private lateinit var server: MockWebServer
    private lateinit var preferences: AppPreferences
    private lateinit var tokenStore: SecureDeviceTokenStore

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        preferences = mockk()
        tokenStore = mockk()
        coEvery { preferences.getOrCreateDeviceUuid() } returns "device-uuid-1"
        coEvery { tokenStore.readTokenOrNull() } returns "test-device-token"
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `adds device headers to protected requests`() {
        server.enqueue(MockResponse().setResponseCode(200))
        val client = OkHttpClient.Builder()
            .addInterceptor(AuthInterceptor(preferences, tokenStore))
            .build()

        client.newCall(
            Request.Builder()
                .url(server.url("/api/v1/devices/heartbeat/"))
                .post(ByteArray(0).toRequestBody(null))
                .build(),
        ).execute()

        val recorded = server.takeRequest()
        assertEquals("test-device-token", recorded.getHeader(AuthInterceptor.HEADER_DEVICE_TOKEN))
        assertEquals("device-uuid-1", recorded.getHeader(AuthInterceptor.HEADER_DEVICE_ID))
    }

    @Test
    fun `does not add device headers to pairing`() {
        server.enqueue(MockResponse().setResponseCode(200))
        val client = OkHttpClient.Builder()
            .addInterceptor(AuthInterceptor(preferences, tokenStore))
            .build()

        client.newCall(
            Request.Builder()
                .url(server.url("/api/v1/devices/pair/"))
                .post(ByteArray(0).toRequestBody(null))
                .build(),
        ).execute()

        val recorded = server.takeRequest()
        assertNull(recorded.getHeader(AuthInterceptor.HEADER_DEVICE_TOKEN))
        assertNull(recorded.getHeader(AuthInterceptor.HEADER_DEVICE_ID))
    }

    @Test
    fun `does not add device headers to health`() {
        server.enqueue(MockResponse().setResponseCode(200))
        val client = OkHttpClient.Builder()
            .addInterceptor(AuthInterceptor(preferences, tokenStore))
            .build()

        client.newCall(
            Request.Builder()
                .url(server.url("/api/health/"))
                .get()
                .build(),
        ).execute()

        val recorded = server.takeRequest()
        assertNull(recorded.getHeader(AuthInterceptor.HEADER_DEVICE_TOKEN))
        assertNull(recorded.getHeader(AuthInterceptor.HEADER_DEVICE_ID))
    }

    @Test
    fun `isPublicPath covers trailing slash variants`() {
        assertTrue(AuthInterceptor.isPublicPath("/api/health/"))
        assertTrue(AuthInterceptor.isPublicPath("/api/health"))
        assertTrue(AuthInterceptor.isPublicPath("/api/v1/devices/pair/"))
        assertTrue(AuthInterceptor.isPublicPath("/api/v1/devices/pair"))
    }
}
