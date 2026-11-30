package ru.vkysno.app.data.remote.kitchen

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.vkysno.app.core.datastore.AppPreferences
import ru.vkysno.app.core.security.SecureDeviceTokenStore
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory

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
    fun `stop after start does not leave started state for reconnect`() = runBlocking {
        val preferences = mockk<AppPreferences>()
        val tokenStore = mockk<SecureDeviceTokenStore>()
        every { preferences.serverBaseUrl } returns MutableStateFlow("http://192.168.0.5:8000")
        coEvery { preferences.getOrCreateDeviceUuid() } returns "device-1"
        coEvery { tokenStore.readTokenOrNull() } coAnswers {
            // Simulate slow token read cancelled by stop().
            throw CancellationException("cancelled")
        }
        val client = KitchenWebSocketClient(
            preferences,
            tokenStore,
            Moshi.Builder().addLast(KotlinJsonAdapterFactory()).build(),
        )
        client.start()
        client.stop()
        assertEquals(KitchenWsState.Disconnected, client.state.value)
        // stop() increments generation; a cancelled connect must not reconnect.
        assertTrue(client.state.value == KitchenWsState.Disconnected)
    }
}
