package ru.vkysno.app.core.security

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import java.security.UnrecoverableKeyException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.inject.Inject
import javax.inject.Singleton

/**
 * AES/GCM encryption backed by Android Keystore.
 * Plaintext Device Token must never be logged or shown in UI.
 */
@Singleton
class DeviceTokenCipher internal constructor(private val alias: String) {
    @Inject constructor() : this(KEY_ALIAS)

    fun encrypt(plaintext: String): EncryptedPayload {
        return AesGcmCrypto.encrypt(plaintext, getOrCreateKey())
    }

    fun decrypt(payload: EncryptedPayload): String {
        val key = getExistingKey()
            ?: throw TokenDecryptionException("Keystore key is missing")
        try {
            return AesGcmCrypto.decrypt(payload, key)
        } catch (e: UnrecoverableKeyException) {
            throw TokenDecryptionException("Keystore key is unrecoverable", e)
        }
    }

    fun deleteKey() {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        if (keyStore.containsAlias(alias)) {
            keyStore.deleteEntry(alias)
        }
    }

    fun hasKey(): Boolean {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        return keyStore.containsAlias(alias)
    }

    private fun getOrCreateKey(): SecretKey {
        getExistingKey()?.let { return it }
        val keyGenerator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES,
            ANDROID_KEYSTORE,
        )
        val spec = KeyGenParameterSpec.Builder(
            alias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
            .build()
        keyGenerator.init(spec)
        return keyGenerator.generateKey()
    }

    private fun getExistingKey(): SecretKey? {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        if (!keyStore.containsAlias(alias)) return null
        return (keyStore.getEntry(alias, null) as? KeyStore.SecretKeyEntry)?.secretKey
    }

    companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val KEY_ALIAS = "vkysno_device_token_aes"
    }
}

data class EncryptedPayload(
    val ciphertextBase64: String,
    val ivBase64: String,
)

class TokenDecryptionException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)
