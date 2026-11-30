package ru.vkysno.app.core.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import javax.crypto.KeyGenerator

class AesGcmCryptoTest {

    private fun newKey() = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    @Test
    fun `encrypt then decrypt roundtrip`() {
        val key = newKey()
        val payload = AesGcmCrypto.encrypt("super-secret-token", key)
        assertNotEquals("super-secret-token", payload.ciphertextBase64)
        val plain = AesGcmCrypto.decrypt(payload, key)
        assertEquals("super-secret-token", plain)
    }

    @Test
    fun `tampered ciphertext fails decryption`() {
        val key = newKey()
        val payload = AesGcmCrypto.encrypt("token", key)
        val tampered = payload.copy(
            ciphertextBase64 = payload.ciphertextBase64.dropLast(2) + "AA",
        )
        assertThrows(TokenDecryptionException::class.java) {
            AesGcmCrypto.decrypt(tampered, key)
        }
    }

    @Test
    fun `wrong key fails decryption`() {
        val payload = AesGcmCrypto.encrypt("token", newKey())
        assertThrows(TokenDecryptionException::class.java) {
            AesGcmCrypto.decrypt(payload, newKey())
        }
    }

    @Test
    fun `iv is randomized per encryption`() {
        val key = newKey()
        val a = AesGcmCrypto.encrypt("token", key)
        val b = AesGcmCrypto.encrypt("token", key)
        assertNotEquals(a.ivBase64, b.ivBase64)
        assertNotEquals(a.ciphertextBase64, b.ciphertextBase64)
    }
}
