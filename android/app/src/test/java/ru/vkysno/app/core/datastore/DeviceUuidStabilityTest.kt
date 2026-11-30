package ru.vkysno.app.core.datastore

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class DeviceUuidStabilityTest {

    @Test
    fun `uuid is stable across repeated getOrCreate calls`() = runBlocking {
        val prefs = AppPreferences(RuntimeEnvironment.getApplication())
        val first = prefs.getOrCreateDeviceUuid()
        val second = prefs.getOrCreateDeviceUuid()
        assertEquals(first, second)
        assertTrueUuid(first)
    }

    @Test
    fun `clear registration removes uuid so a new one is generated`() = runBlocking {
        val prefs = AppPreferences(RuntimeEnvironment.getApplication())
        val first = prefs.getOrCreateDeviceUuid()
        prefs.clearRegistrationData()
        val second = prefs.getOrCreateDeviceUuid()
        assertNotEquals(first, second)
    }

    private fun assertTrueUuid(value: String) {
        assertEquals(36, value.length)
        assertEquals(4, value.count { it == '-' })
    }
}
