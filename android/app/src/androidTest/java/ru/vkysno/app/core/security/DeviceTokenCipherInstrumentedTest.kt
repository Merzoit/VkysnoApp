package ru.vkysno.app.core.security

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import ru.vkysno.app.core.datastore.AppPreferences
import kotlinx.coroutines.runBlocking

@RunWith(AndroidJUnit4::class)
class DeviceTokenCipherInstrumentedTest {

    @Test
    fun keystoreEncryptDecryptRoundtrip() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val cipher = DeviceTokenCipher()
        cipher.deleteKey()
        val store = SecureDeviceTokenStore(AppPreferences(context), cipher)
        store.clear()
        store.saveToken("instrumented-secret")
        assertEquals("instrumented-secret", store.readTokenOrNull())
        store.clear()
    }

    @Test
    fun missingKeyAfterDeleteFailsDecrypt() {
        val cipher = DeviceTokenCipher()
        val payload = cipher.encrypt("x")
        cipher.deleteKey()
        assertThrows(TokenDecryptionException::class.java) {
            cipher.decrypt(payload)
        }
    }
}
