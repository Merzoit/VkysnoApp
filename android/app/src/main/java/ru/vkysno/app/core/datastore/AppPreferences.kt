package ru.vkysno.app.core.datastore

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.preferencesDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import ru.vkysno.app.core.security.EncryptedPayload
import java.io.IOException
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "vkysno_prefs")

@Singleton
class AppPreferences @Inject constructor(
    @ApplicationContext context: Context,
) {
    private val dataStore = context.dataStore

    val serverBaseUrl: Flow<String?> = dataStore.data
        .catch { e ->
            if (e is IOException) emit(emptyPreferences()) else throw e
        }
        .map { it[PreferencesKeys.SERVER_BASE_URL] }

    val deviceUuid: Flow<String?> = dataStore.data
        .catch { e ->
            if (e is IOException) emit(emptyPreferences()) else throw e
        }
        .map { it[PreferencesKeys.DEVICE_UUID] }

    val encryptedToken: Flow<EncryptedPayload?> = dataStore.data
        .catch { e ->
            if (e is IOException) emit(emptyPreferences()) else throw e
        }
        .map { prefs ->
            val ct = prefs[PreferencesKeys.DEVICE_TOKEN_CIPHERTEXT]
            val iv = prefs[PreferencesKeys.DEVICE_TOKEN_IV]
            if (ct != null && iv != null) EncryptedPayload(ct, iv) else null
        }

    val lastHealthCheckAt: Flow<String?> = dataStore.data
        .catch { e ->
            if (e is IOException) emit(emptyPreferences()) else throw e
        }
        .map { it[PreferencesKeys.LAST_HEALTH_CHECK_AT] }

    val deviceAuthRevoked: Flow<Boolean> = dataStore.data
        .catch { e ->
            if (e is IOException) emit(emptyPreferences()) else throw e
        }
        .map { it[PreferencesKeys.DEVICE_AUTH_REVOKED] == true }

    val encryptedUserAccessToken: Flow<EncryptedPayload?> = dataStore.data
        .catch { e ->
            if (e is IOException) emit(emptyPreferences()) else throw e
        }
        .map { prefs ->
            val ct = prefs[PreferencesKeys.USER_ACCESS_TOKEN_CIPHERTEXT]
            val iv = prefs[PreferencesKeys.USER_ACCESS_TOKEN_IV]
            if (ct != null && iv != null) EncryptedPayload(ct, iv) else null
        }

    val userRole: Flow<String?> = dataStore.data
        .catch { e ->
            if (e is IOException) emit(emptyPreferences()) else throw e
        }
        .map { it[PreferencesKeys.USER_ROLE] }

    val userUsername: Flow<String?> = dataStore.data
        .catch { e ->
            if (e is IOException) emit(emptyPreferences()) else throw e
        }
        .map { it[PreferencesKeys.USER_USERNAME] }

    suspend fun setServerBaseUrl(url: String) {
        dataStore.edit { it[PreferencesKeys.SERVER_BASE_URL] = url }
    }

    /**
     * Returns existing device UUID or generates and persists a new one.
     * UUID is stable across app restarts and is not a secret.
     */
    suspend fun getOrCreateDeviceUuid(): String {
        var created: String? = null
        dataStore.edit { prefs ->
            val existing = prefs[PreferencesKeys.DEVICE_UUID]
            if (existing.isNullOrBlank()) {
                val uuid = UUID.randomUUID().toString()
                prefs[PreferencesKeys.DEVICE_UUID] = uuid
                created = uuid
            } else {
                created = existing
            }
        }
        return requireNotNull(created)
    }

    suspend fun saveEncryptedToken(payload: EncryptedPayload) {
        dataStore.edit { prefs ->
            prefs[PreferencesKeys.DEVICE_TOKEN_CIPHERTEXT] = payload.ciphertextBase64
            prefs[PreferencesKeys.DEVICE_TOKEN_IV] = payload.ivBase64
        }
    }

    suspend fun clearEncryptedToken() {
        dataStore.edit { prefs ->
            prefs.remove(PreferencesKeys.DEVICE_TOKEN_CIPHERTEXT)
            prefs.remove(PreferencesKeys.DEVICE_TOKEN_IV)
        }
    }

    suspend fun setLastHealthCheckAt(isoTimestamp: String) {
        dataStore.edit { it[PreferencesKeys.LAST_HEALTH_CHECK_AT] = isoTimestamp }
    }

    suspend fun setDeviceAuthRevoked(revoked: Boolean) {
        dataStore.edit { prefs ->
            if (revoked) {
                prefs[PreferencesKeys.DEVICE_AUTH_REVOKED] = true
            } else {
                prefs.remove(PreferencesKeys.DEVICE_AUTH_REVOKED)
            }
        }
    }

    suspend fun saveEncryptedUserAccessToken(payload: EncryptedPayload) {
        dataStore.edit { prefs ->
            prefs[PreferencesKeys.USER_ACCESS_TOKEN_CIPHERTEXT] = payload.ciphertextBase64
            prefs[PreferencesKeys.USER_ACCESS_TOKEN_IV] = payload.ivBase64
        }
    }

    suspend fun clearEncryptedUserAccessToken() {
        dataStore.edit { prefs ->
            prefs.remove(PreferencesKeys.USER_ACCESS_TOKEN_CIPHERTEXT)
            prefs.remove(PreferencesKeys.USER_ACCESS_TOKEN_IV)
        }
    }

    suspend fun setUserSession(role: String, username: String) {
        dataStore.edit { prefs ->
            prefs[PreferencesKeys.USER_ROLE] = role
            prefs[PreferencesKeys.USER_USERNAME] = username
        }
    }

    suspend fun clearUserSession() {
        dataStore.edit { prefs ->
            prefs.remove(PreferencesKeys.USER_ACCESS_TOKEN_CIPHERTEXT)
            prefs.remove(PreferencesKeys.USER_ACCESS_TOKEN_IV)
            prefs.remove(PreferencesKeys.USER_ROLE)
            prefs.remove(PreferencesKeys.USER_USERNAME)
        }
    }

    suspend fun clearRegistrationData() {
        dataStore.edit { prefs ->
            prefs.remove(PreferencesKeys.DEVICE_TOKEN_CIPHERTEXT)
            prefs.remove(PreferencesKeys.DEVICE_TOKEN_IV)
            prefs.remove(PreferencesKeys.DEVICE_UUID)
            prefs.remove(PreferencesKeys.LAST_HEALTH_CHECK_AT)
            prefs.remove(PreferencesKeys.DEVICE_AUTH_REVOKED)
            prefs.remove(PreferencesKeys.USER_ACCESS_TOKEN_CIPHERTEXT)
            prefs.remove(PreferencesKeys.USER_ACCESS_TOKEN_IV)
            prefs.remove(PreferencesKeys.USER_ROLE)
            prefs.remove(PreferencesKeys.USER_USERNAME)
            // Server URL is kept so reconnect is easier after re-pairing.
        }
    }

    suspend fun clearAll() {
        dataStore.edit { it.clear() }
    }
}
