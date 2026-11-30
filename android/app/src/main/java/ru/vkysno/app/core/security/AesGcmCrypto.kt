package ru.vkysno.app.core.security

import java.util.Base64
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Pure AES/GCM helpers used by [DeviceTokenCipher] and unit tests.
 * Does not touch Android Keystore — callers supply the [SecretKey].
 */
object AesGcmCrypto {
    const val TRANSFORMATION = "AES/GCM/NoPadding"
    const val GCM_TAG_LENGTH_BITS = 128

    fun encrypt(plaintext: String, key: SecretKey): EncryptedPayload {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        return EncryptedPayload(
            ciphertextBase64 = Base64.getEncoder().encodeToString(ciphertext),
            ivBase64 = Base64.getEncoder().encodeToString(iv),
        )
    }

    fun decrypt(payload: EncryptedPayload, key: SecretKey): String {
        try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            val iv = Base64.getDecoder().decode(payload.ivBase64)
            val ciphertext = Base64.getDecoder().decode(payload.ciphertextBase64)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv))
            return String(cipher.doFinal(ciphertext), Charsets.UTF_8)
        } catch (e: AEADBadTagException) {
            throw TokenDecryptionException("Token ciphertext is invalid or tampered", e)
        } catch (e: TokenDecryptionException) {
            throw e
        } catch (e: Exception) {
            throw TokenDecryptionException("Failed to decrypt device token", e)
        }
    }
}
