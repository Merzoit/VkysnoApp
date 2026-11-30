package ru.vkysno.app.core.datastore

import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey

object PreferencesKeys {
    val SERVER_BASE_URL = stringPreferencesKey("server_base_url")
    val DEVICE_UUID = stringPreferencesKey("device_uuid")
    val DEVICE_TOKEN_CIPHERTEXT = stringPreferencesKey("device_token_ciphertext")
    val DEVICE_TOKEN_IV = stringPreferencesKey("device_token_iv")
    val LAST_HEALTH_CHECK_AT = stringPreferencesKey("last_health_check_at")
    val DEVICE_AUTH_REVOKED = booleanPreferencesKey("device_auth_revoked")
}
