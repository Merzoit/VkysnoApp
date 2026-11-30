package ru.vkysno.app.core.security

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import ru.vkysno.app.core.datastore.AppPreferences
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * Uses an in-memory AES key stand-in so unit tests do not depend on Android Keystore.
 * Production [DeviceTokenCipher] wraps the same [AesGcmCrypto] algorithm with Keystore.
 */
private class InMemoryCipher(
    private val key: SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey(),
    private var deleted: Boolean = false,
) {
    fun encrypt(plaintext: String): EncryptedPayload {
        check(!deleted)
        return AesGcmCrypto.encrypt(plaintext, key)
    }

    fun decrypt(payload: EncryptedPayload): String {
        if (deleted) throw TokenDecryptionException("Keystore key is missing")
        return AesGcmCrypto.decrypt(payload, key)
    }

    fun deleteKey() {
        deleted = true
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class SecureDeviceTokenStoreTest {

    @Test
    fun `ciphertext in preferences is not plaintext`() = runBlocking {
        val prefs = AppPreferences(RuntimeEnvironment.getApplication())
        val cipher = InMemoryCipher()
        val encrypted = cipher.encrypt("plain-token-value")
        prefs.saveEncryptedToken(encrypted)

        val stored = prefs.encryptedToken.first()!!
        assertNotEquals("plain-token-value", stored.ciphertextBase64)
        assertEquals("plain-token-value", cipher.decrypt(stored))
    }

    @Test
    fun `clear removes encrypted payload`() = runBlocking {
        val prefs = AppPreferences(RuntimeEnvironment.getApplication())
        val cipher = InMemoryCipher()
        prefs.saveEncryptedToken(cipher.encrypt("plain-token-value"))
        prefs.clearEncryptedToken()
        cipher.deleteKey()
        assertNull(prefs.encryptedToken.first())
    }

    @Test
    fun `missing key raises decryption error`() {
        val cipher = InMemoryCipher()
        val payload = cipher.encrypt("plain-token-value")
        cipher.deleteKey()
        assertThrows(TokenDecryptionException::class.java) {
            cipher.decrypt(payload)
        }
    }
}
