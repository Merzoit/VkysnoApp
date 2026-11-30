package ru.vkysno.app.core.network

import okhttp3.Interceptor
import okhttp3.Response
import okhttp3.logging.HttpLoggingInterceptor
import ru.vkysno.app.BuildConfig
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Debug-only headers/status logging. Never logs request/response bodies
 * (pairing responses contain a one-time Device Token).
 */
@Singleton
class SafeHttpLoggingInterceptor @Inject constructor() : Interceptor {
    private val delegate: HttpLoggingInterceptor? =
        if (BuildConfig.DEBUG) {
            HttpLoggingInterceptor().apply {
                level = HttpLoggingInterceptor.Level.BASIC
                redactHeader(AuthInterceptor.HEADER_DEVICE_TOKEN)
                redactHeader(ru.vkysno.app.core.network.JwtAuthInterceptor.HEADER_AUTHORIZATION)
            }
        } else {
            null
        }

    override fun intercept(chain: Interceptor.Chain): Response {
        return delegate?.intercept(chain) ?: chain.proceed(chain.request())
    }
}
