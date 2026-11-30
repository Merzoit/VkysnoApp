package ru.vkysno.app.core.network

import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.Response
import ru.vkysno.app.core.security.SecureUserTokenStore
import ru.vkysno.app.core.security.TokenDecryptionException
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Adds `Authorization: Bearer <user_jwt>` for endpoints that require user context.
 * Independent from Device Token headers.
 */
@Singleton
class JwtAuthInterceptor @Inject constructor(
    private val userTokenStore: SecureUserTokenStore,
) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val path = request.url.encodedPath
        if (isPublicPath(path)) {
            return chain.proceed(request)
        }

        val token = try {
            runBlocking { userTokenStore.readAccessTokenOrNull() }
        } catch (_: TokenDecryptionException) {
            throw IOException("User token cannot be decrypted; re-login required")
        }

        if (token.isNullOrBlank()) {
            return chain.proceed(request)
        }

        val authenticated = request.newBuilder()
            .header(HEADER_AUTHORIZATION, "Bearer $token")
            .build()
        return chain.proceed(authenticated)
    }

    companion object {
        const val HEADER_AUTHORIZATION = "Authorization"

        fun isPublicPath(path: String): Boolean {
            val normalized = path.trimEnd('/')
            return AuthInterceptor.isPublicPath(path) ||
                normalized.endsWith("/api/v1/auth/login") ||
                normalized.endsWith("/api/v1/auth/refresh")
        }
    }
}
