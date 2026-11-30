package ru.vkysno.app.core.security

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import ru.vkysno.app.core.datastore.AppPreferences
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Encrypted storage for User JWT access token (separate Keystore alias from Device Token).
 */
@Singleton
class SecureUserTokenStore @Inject constructor(
    private val preferences: AppPreferences,
    private val cipher: UserJwtCipher,
) {
    val hasAccessToken: Flow<Boolean> = preferences.encryptedUserAccessToken.map { it != null }

    suspend fun saveAccessToken(plaintext: String) {
        preferences.saveEncryptedUserAccessToken(cipher.encrypt(plaintext))
    }

    suspend fun readAccessTokenOrNull(): String? {
        val payload = preferences.encryptedUserAccessToken.first() ?: return null
        return cipher.decrypt(payload)
    }

    suspend fun clear() {
        preferences.clearEncryptedUserAccessToken()
        cipher.deleteKey()
    }
}

@Singleton
class UserJwtCipher @Inject constructor() {
    fun encrypt(plaintext: String): EncryptedPayload {
        return AesGcmCrypto.encrypt(plaintext, getOrCreateKey())
    }

    fun decrypt(payload: EncryptedPayload): String {
        val key = getExistingKey()
            ?: throw TokenDecryptionException("User JWT keystore key is missing")
        return AesGcmCrypto.decrypt(payload, key)
    }

    fun deleteKey() {
        val keyStore = KeyStore.getInstance(DeviceTokenCipher.ANDROID_KEYSTORE).apply { load(null) }
        if (keyStore.containsAlias(KEY_ALIAS)) {
            keyStore.deleteEntry(KEY_ALIAS)
        }
    }

    private fun getOrCreateKey(): SecretKey {
        getExistingKey()?.let { return it }
        val keyGenerator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES,
            DeviceTokenCipher.ANDROID_KEYSTORE,
        )
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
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
        val keyStore = KeyStore.getInstance(DeviceTokenCipher.ANDROID_KEYSTORE).apply { load(null) }
        if (!keyStore.containsAlias(KEY_ALIAS)) return null
        return (keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.secretKey
    }

    companion object {
        const val KEY_ALIAS = "vkysno_user_jwt_aes"
    }
}
