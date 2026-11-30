package ru.vkysno.app.core.network

import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.Response
import ru.vkysno.app.core.datastore.AppPreferences
import ru.vkysno.app.core.security.SecureDeviceTokenStore
import ru.vkysno.app.core.security.TokenDecryptionException
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Adds Device authentication headers to protected requests.
 * Public endpoints (health, pairing) must not receive Device headers.
 * User JWT can be added later via a separate interceptor without touching Device Token logic.
 */
@Singleton
class AuthInterceptor @Inject constructor(
    private val preferences: AppPreferences,
    private val tokenStore: SecureDeviceTokenStore,
) : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val path = request.url.encodedPath

        if (isPublicPath(path)) {
            return chain.proceed(request)
        }

        val deviceId = runBlocking { preferences.getOrCreateDeviceUuid() }
        val token = try {
            runBlocking { tokenStore.readTokenOrNull() }
        } catch (_: TokenDecryptionException) {
            throw IOException("Device token cannot be decrypted; re-pairing required")
        }

        if (token.isNullOrBlank()) {
            // Do not send empty/missing token headers on protected routes.
            return chain.proceed(request)
        }

        val authenticated = request.newBuilder()
            .header(HEADER_DEVICE_ID, deviceId)
            .header(HEADER_DEVICE_TOKEN, token)
            .build()
        return chain.proceed(authenticated)
    }

    companion object {
        const val HEADER_DEVICE_ID = "X-Device-Id"
        const val HEADER_DEVICE_TOKEN = "X-Device-Token"

        fun isPublicPath(path: String): Boolean {
            val normalized = path.trimEnd('/')
            return normalized == "/api/health" ||
                normalized == "/api/v1/devices/pair" ||
                normalized == "/api/v1/auth/login" ||
                normalized == "/api/v1/auth/refresh" ||
                normalized.endsWith("/api/health") ||
                normalized.endsWith("/api/v1/devices/pair") ||
                normalized.endsWith("/api/v1/auth/login") ||
                normalized.endsWith("/api/v1/auth/refresh")
        }
    }
}
