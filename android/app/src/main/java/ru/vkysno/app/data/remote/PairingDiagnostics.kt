package ru.vkysno.app.data.remote

import android.util.Log
import com.squareup.moshi.JsonAdapter
import com.squareup.moshi.Moshi
import com.squareup.moshi.Types
import okhttp3.ResponseBody
import retrofit2.Response
import ru.vkysno.app.BuildConfig
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Safe pairing failure diagnostics. Never logs pairing codes, device tokens, or JWTs.
 * Full body peek is debug-only; release logs status + exception type only.
 */
@Singleton
class PairingDiagnostics @Inject constructor(
    moshi: Moshi,
) {
    private val mapAdapter: JsonAdapter<Map<String, Any?>> =
        moshi.adapter(Types.newParameterizedType(Map::class.java, String::class.java, Any::class.java))

    fun logHttpFailure(response: Response<*>) {
        val http = response.code()
        val endpoint = ENDPOINT
        val peeked = peekSafeBody(response)
        val structured = extractStructuredCode(peeked.body)
        val message = if (BuildConfig.DEBUG) {
            "PAIRING_FAILED http=$http endpoint=$endpoint" +
                (if (structured != null) " code=$structured" else "") +
                (if (peeked.body != null) " body=${peeked.body}" else " body=<unavailable:${peeked.reason}>")
        } else {
            "PAIRING_FAILED http=$http endpoint=$endpoint" +
                (if (structured != null) " code=$structured" else "")
        }
        warn(message)
    }

    fun logNetworkFailure(throwable: Throwable) {
        warn(
            "PAIRING_FAILED endpoint=$ENDPOINT network=${throwable.javaClass.simpleName}" +
                if (BuildConfig.DEBUG) " message=${throwable.message}" else "",
        )
    }

    fun logSerializationFailure(throwable: Throwable) {
        warn(
            "PAIRING_FAILED endpoint=$ENDPOINT serialization=${throwable.javaClass.simpleName}" +
                if (BuildConfig.DEBUG) " message=${throwable.message}" else "",
        )
    }

    /** Never let diagnostics break pairing; android.util.Log is unmocked on plain JVM. */
    private fun warn(message: String) {
        try {
            Log.w(TAG, message)
        } catch (_: Throwable) {
            // no-op in unit tests without Robolectric/Log shadow
        }
    }

    /**
     * Uses [okhttp3.Response.peekBody] so Retrofit can still consume [Response.errorBody].
     */
    fun peekSafeBody(response: Response<*>): PeekedBody {
        return try {
            val peeked = response.raw().peekBody(MAX_PEEK_BYTES)
            val raw = peeked.string()
            PeekedBody(body = redactSensitiveJson(raw), reason = null)
        } catch (e: Exception) {
            PeekedBody(body = null, reason = e.javaClass.simpleName)
        }
    }

    fun redactSensitiveJson(raw: String): String {
        if (raw.isBlank()) return raw
        return try {
            val map = mapAdapter.fromJson(raw) ?: return raw
            val redacted = map.mapValues { (key, value) ->
                if (SENSITIVE_KEYS.any { it.equals(key, ignoreCase = true) }) {
                    REDACTED
                } else {
                    value
                }
            }
            mapAdapter.toJson(redacted)
        } catch (_: Exception) {
            // Non-JSON or unparsable — do not echo potentially sensitive plaintext.
            "<non-json-or-unparsed len=${raw.length}>"
        }
    }

    fun extractStructuredCode(safeBody: String?): String? {
        if (safeBody.isNullOrBlank()) return null
        return try {
            val map = mapAdapter.fromJson(safeBody) ?: return null
            // Domain envelope: {"error":{"code":"..."}}
            val errorObj = map["error"]
            if (errorObj is Map<*, *>) {
                errorObj["code"]?.toString()?.takeIf { it.isNotBlank() }?.let { return it }
            }
            // DRF field errors include "code" key for pairing-code failures (field name, not secret).
            when (val codeField = map["code"]) {
                is List<*> -> codeField.firstOrNull()?.toString()
                is String -> codeField
                else -> null
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Reads error body for mapping without relying on a prior peek.
     * Prefer [peekSafeBody] for diagnostics before this when both are needed.
     */
    fun readErrorBodySafely(errorBody: ResponseBody?): String {
        return try {
            errorBody?.string().orEmpty()
        } catch (_: IOException) {
            ""
        }
    }

    data class PeekedBody(
        val body: String?,
        val reason: String?,
    )

    companion object {
        const val TAG = "PairingDiagnostics"
        const val ENDPOINT = "api/v1/devices/pair/"
        private const val MAX_PEEK_BYTES = 64L * 1024L
        private const val REDACTED = "***"
        // Do NOT redact DRF field key "code" in error responses — values are messages, not secrets.
        // Never log request bodies (pairing code lives only there).
        private val SENSITIVE_KEYS = setOf(
            "device_token",
            "access",
            "refresh",
            "authorization",
            "password",
            "token",
            "auth_token",
            "raw_token",
            "pairing_code",
        )
    }
}
