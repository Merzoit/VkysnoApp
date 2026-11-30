package ru.vkysno.app.core.security

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import ru.vkysno.app.core.datastore.AppPreferences
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Sole place that encrypts/decrypts Device Token.
 * Callers receive plaintext only ephemerally for authenticated requests.
 */
@Singleton
class SecureDeviceTokenStore @Inject constructor(
    private val preferences: AppPreferences,
    private val cipher: DeviceTokenCipher,
) {
    val hasToken: Flow<Boolean> = preferences.encryptedToken.map { it != null }

    suspend fun saveToken(plaintextToken: String) {
        val encrypted = cipher.encrypt(plaintextToken)
        preferences.saveEncryptedToken(encrypted)
    }

    suspend fun readTokenOrNull(): String? {
        val payload = preferences.encryptedToken.first() ?: return null
        return cipher.decrypt(payload)
    }

    suspend fun clear() {
        preferences.clearEncryptedToken()
        cipher.deleteKey()
    }
}
