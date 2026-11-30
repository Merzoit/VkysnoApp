package ru.vkysno.app.core.network

import okhttp3.Interceptor
import okhttp3.Response
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Blocks requests to URLs that violate the LAN HTTP / HTTPS policy
 * before Device Token headers can leave the device.
 */
@Singleton
class ServerUrlPolicyInterceptor @Inject constructor() : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val url = chain.request().url
        val deny = ServerUrlValidator.denyReasonForRequestUrl(url)
        if (deny != null) {
            throw IOException(deny)
        }
        return chain.proceed(chain.request())
    }
}
