package ru.vkysno.app.core.network

import java.net.URI

object ServerUrlValidator {

    data class Result(
        val isValid: Boolean,
        val normalizedUrl: String? = null,
        val errorMessage: String? = null,
    )

    /**
     * Validates and normalizes a backend base URL.
     * Ensures scheme, host, no path required beyond optional trailing slash stripping.
     * Result never ends with `/` (except scheme://host[:port] form without trailing slash).
     */
    fun validateAndNormalize(raw: String): Result {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) {
            return Result(false, errorMessage = "Введите адрес сервера")
        }
        if (' ' in trimmed) {
            return Result(false, errorMessage = "Адрес не должен содержать пробелы")
        }

        val withScheme = when {
            trimmed.startsWith("http://", ignoreCase = true) -> trimmed
            trimmed.startsWith("https://", ignoreCase = true) -> trimmed
            else -> "http://$trimmed"
        }

        val uri = try {
            URI(withScheme)
        } catch (_: Exception) {
            return Result(false, errorMessage = "Некорректный URL")
        }

        val scheme = uri.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") {
            return Result(false, errorMessage = "Допустимы только http:// или https://")
        }
        if (uri.host.isNullOrBlank()) {
            return Result(false, errorMessage = "Укажите хост или IP-адрес")
        }
        if (uri.userInfo != null) {
            return Result(false, errorMessage = "Учётные данные в URL не поддерживаются")
        }

        val path = uri.path.orEmpty()
        if (path.isNotEmpty() && path != "/") {
            return Result(
                false,
                errorMessage = "Укажите только адрес сервера без пути (например http://192.168.1.10:8000)",
            )
        }

        val authority = buildString {
            append(uri.host)
            if (uri.port != -1) {
                append(':')
                append(uri.port)
            }
        }
        val normalized = "$scheme://$authority"
        return Result(true, normalizedUrl = normalized)
    }

    fun join(baseUrl: String, path: String): String {
        val base = baseUrl.trimEnd('/')
        val p = if (path.startsWith("/")) path else "/$path"
        return base + p
    }
}
