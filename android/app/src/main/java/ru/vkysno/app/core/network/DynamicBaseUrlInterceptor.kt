package ru.vkysno.app.core.network

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.Response
import ru.vkysno.app.core.datastore.AppPreferences
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Rewrites request host/port from the configured server base URL.
 * Retrofit is created once with a placeholder base URL.
 */
@Singleton
class DynamicBaseUrlInterceptor @Inject constructor(
    private val preferences: AppPreferences,
) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val original = chain.request()
        val base = runBlocking { preferences.serverBaseUrl.first() }
            ?: throw IOException("Адрес сервера не настроен")

        val denyStored = ServerUrlValidator.denyReasonForBaseUrl(base)
        if (denyStored != null) {
            throw IOException(denyStored)
        }

        val baseHttpUrl = base.toHttpUrlOrNull()
            ?: throw IOException("Некорректный адрес сервера")

        val newUrl = original.url.newBuilder()
            .scheme(baseHttpUrl.scheme)
            .host(baseHttpUrl.host)
            .port(baseHttpUrl.port)
            .build()

        return chain.proceed(original.newBuilder().url(newUrl).build())
    }
}
