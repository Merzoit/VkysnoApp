package ru.vkysno.app.core.network

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI
import java.util.Locale

/**
 * Validates and normalizes backend base URLs.
 *
 * HTTPS is allowed for valid hosts.
 * HTTP is allowed only for private / loopback literal addresses — never for
 * public IPs or arbitrary domain names (Device Token must not leave the LAN
 * over cleartext).
 */
object ServerUrlValidator {

    data class Result(
        val isValid: Boolean,
        val normalizedUrl: String? = null,
        val errorMessage: String? = null,
    )

    fun validateAndNormalize(raw: String): Result {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) {
            return Result(false, errorMessage = "Введите адрес сервера")
        }
        if (trimmed.any { it.isWhitespace() }) {
            return Result(false, errorMessage = "Адрес не должен содержать пробелы")
        }
        // Reject userinfo / encoding tricks before URI parsing normalizes them away.
        if (trimmed.contains('@')) {
            return Result(false, errorMessage = "Учётные данные в URL не поддерживаются")
        }
        if (PERCENT_IN_AUTHORITY.containsMatchIn(trimmed)) {
            return Result(false, errorMessage = "URL encoding в адресе сервера не допускается")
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

        if (!uri.isAbsolute || uri.rawSchemeSpecificPart.isNullOrBlank()) {
            return Result(false, errorMessage = "Некорректный URL")
        }
        if (uri.userInfo != null || !uri.rawUserInfo.isNullOrEmpty()) {
            return Result(false, errorMessage = "Учётные данные в URL не поддерживаются")
        }

        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        if (scheme != "http" && scheme != "https") {
            return Result(false, errorMessage = "Допустимы только http:// или https://")
        }

        val host = uri.host
        if (host.isNullOrBlank()) {
            return Result(false, errorMessage = "Укажите хост или IP-адрес")
        }
        // Reject hosts that URI decoded from unusual forms differently than raw input suggests.
        if (host != host.trim() || host.contains(' ') || host.contains('%')) {
            return Result(false, errorMessage = "Некорректный хост")
        }

        val path = uri.path.orEmpty()
        if (path.isNotEmpty() && path != "/") {
            return Result(
                false,
                errorMessage = "Укажите только адрес сервера без пути (например http://192.168.1.10:8000)",
            )
        }
        if (!uri.rawQuery.isNullOrEmpty() || uri.fragment != null) {
            return Result(false, errorMessage = "Query и fragment в адресе сервера не допускаются")
        }

        val policyError = evaluateTransportPolicy(scheme, host)
        if (policyError != null) {
            return Result(false, errorMessage = policyError)
        }

        val authority = buildString {
            append(formatHostForUrl(host))
            if (uri.port != -1) {
                append(':')
                append(uri.port)
            }
        }
        return Result(true, normalizedUrl = "$scheme://$authority")
    }

    /**
     * Network-layer check for a fully resolved request URL (scheme + host + port).
     * Returns null when allowed, otherwise a user-facing reason.
     */
    fun denyReasonForRequestUrl(url: HttpUrl): String? {
        return evaluateTransportPolicy(url.scheme.lowercase(Locale.ROOT), url.host)
    }

    fun denyReasonForBaseUrl(baseUrl: String): String? {
        val parsed = validateAndNormalize(baseUrl)
        return if (parsed.isValid) null else parsed.errorMessage
    }

    fun isAllowedRequestUrl(url: HttpUrl): Boolean = denyReasonForRequestUrl(url) == null

    fun join(baseUrl: String, path: String): String {
        val base = baseUrl.trimEnd('/')
        val p = if (path.startsWith("/")) path else "/$path"
        return base + p
    }

    private fun evaluateTransportPolicy(scheme: String, host: String): String? {
        return when (scheme) {
            "https" -> null
            "http" -> {
                val address = parseLiteralIp(host)
                    ?: return "HTTP разрешён только для частных IP в LAN (не для доменов)"
                if (!isPrivateOrLoopback(address)) {
                    "HTTP запрещён для публичных адресов. Используйте HTTPS или частный LAN IP"
                } else {
                    null
                }
            }
            else -> "Допустимы только http:// или https://"
        }
    }

    /**
     * Parses host as an IP literal only — no DNS lookup.
     * Rejects IPv4-mapped IPv6 forms unless the embedded address is private/loopback
     * after unwrapping (mapped public addresses are denied for HTTP by [isPrivateOrLoopback]).
     */
    fun parseLiteralIp(host: String): InetAddress? {
        val candidate = host.removePrefix("[").removeSuffix("]")
        // Reject decimal/octal/hex IPv4 shortcuts (e.g. 3232235876, 015.016.0.1).
        if (looksLikeNonCanonicalIpv4(candidate)) {
            return null
        }
        return try {
            // getByName on a literal does not perform DNS; on a hostname it would — guard below.
            if (!isIpLiteral(candidate)) return null
            InetAddress.getByName(candidate)
        } catch (_: Exception) {
            null
        }
    }

    fun isPrivateOrLoopback(address: InetAddress): Boolean {
        // Unspecified addresses (0.0.0.0 / ::) must never be treated as LAN-safe.
        if (address.isAnyLocalAddress || isUnspecifiedAddress(address)) {
            return false
        }
        if (address.isLoopbackAddress) return true

        // Unwrap IPv4-mapped IPv6 (::ffff:a.b.c.d) and evaluate the embedded IPv4.
        val ipv4 = unwrapIpv4(address) ?: run {
            if (address is Inet6Address) {
                return isUniqueLocalOrLinkLocalIpv6(address)
            }
            return false
        }

        val bytes = ipv4.address
        if (bytes.size != 4) return false
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        return when {
            b0 == 0 -> false // 0.0.0.0/8 unspecified — not LAN
            b0 == 10 -> true // 10.0.0.0/8
            b0 == 172 && b1 in 16..31 -> true // 172.16.0.0/12
            b0 == 192 && b1 == 168 -> true // 192.168.0.0/16
            b0 == 127 -> true // loopback
            else -> false
        }
    }

    private fun isUnspecifiedAddress(address: InetAddress): Boolean {
        val bytes = address.address
        return bytes.isNotEmpty() && bytes.all { it == 0.toByte() }
    }

    private fun isUniqueLocalOrLinkLocalIpv6(address: Inet6Address): Boolean {
        val bytes = address.address
        if (bytes.size != 16) return false
        // fe80::/10 link-local
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        if (b0 == 0xfe && (b1 and 0xc0) == 0x80) return true
        // fc00::/7 ULA
        if ((b0 and 0xfe) == 0xfc) return true
        return false
    }

    private fun unwrapIpv4(address: InetAddress): InetAddress? {
        if (address.address.size == 4) return address
        if (address is Inet6Address && address.isIPv4CompatibleAddress) {
            return InetAddress.getByAddress(address.address.copyOfRange(12, 16))
        }
        // IPv4-mapped: ::ffff:x.x.x.x
        if (address is Inet6Address) {
            val b = address.address
            val mapped = b[0] == 0.toByte() && b[1] == 0.toByte() && b[2] == 0.toByte() &&
                b[3] == 0.toByte() && b[4] == 0.toByte() && b[5] == 0.toByte() &&
                b[6] == 0.toByte() && b[7] == 0.toByte() && b[8] == 0.toByte() &&
                b[9] == 0.toByte() && b[10] == 0xff.toByte() && b[11] == 0xff.toByte()
            if (mapped) {
                return InetAddress.getByAddress(b.copyOfRange(12, 16))
            }
        }
        return null
    }

    private fun isIpLiteral(host: String): Boolean {
        if (IPV4_DOTTED.matches(host)) return true
        if (host.contains(':')) {
            // IPv6 literal, including IPv4-mapped forms like ::ffff:192.168.1.10
            val compact = host.removePrefix("[").removeSuffix("]")
            return compact.all { it.isDigit() || it in "abcdefABCDEF:." } &&
                compact.count { it == ':' } >= 2
        }
        return false
    }

    private fun looksLikeNonCanonicalIpv4(host: String): Boolean {
        // IPv6 / IPv4-mapped literals are handled separately.
        if (host.contains(':')) return false
        if (!host.any { it.isDigit() }) return false
        // Single integer IPv4, or octal/leading-zero ambiguous forms that are not dotted-decimal.
        if (host.all { it.isDigit() }) return true
        if (host.contains('.') && !IPV4_DOTTED.matches(host)) {
            // e.g. 015.016.0.1 or 192.168.1
            return true
        }
        return false
    }

    private fun formatHostForUrl(host: String): String {
        return if (host.contains(':') && !host.startsWith("[")) {
            "[$host]"
        } else {
            host
        }
    }

    private val IPV4_DOTTED =
        Regex("""^(?:25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)(?:\.(?:25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)){3}$""")

    private val PERCENT_IN_AUTHORITY =
        Regex("""(?i)^(?:https?://)?[^/?#]*%""")
}

/** Convenience for OkHttp URL strings. */
fun String.toAllowedHttpUrlOrNull(): HttpUrl? {
    val url = this.toHttpUrlOrNull() ?: return null
    return if (ServerUrlValidator.isAllowedRequestUrl(url)) url else null
}
