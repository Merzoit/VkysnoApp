package ru.vkysno.app.data.remote

import com.squareup.moshi.JsonAdapter
import com.squareup.moshi.Moshi
import com.squareup.moshi.Types
import okhttp3.ResponseBody
import ru.vkysno.app.domain.model.AppError
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class NetworkErrorMapper @Inject constructor(
    moshi: Moshi,
) {
    private val mapAdapter: JsonAdapter<Map<String, Any?>> =
        moshi.adapter(Types.newParameterizedType(Map::class.java, String::class.java, Any::class.java))

    fun fromThrowable(t: Throwable): AppError {
        return when (t) {
            is SocketTimeoutException -> AppError.Timeout
            is UnknownHostException -> AppError.ServerUnreachable
            is IOException -> AppError.Network(t.message ?: "Ошибка сети")
            else -> AppError.Unknown(t.message ?: "Неизвестная ошибка")
        }
    }

    fun fromHttp(code: Int, errorBody: ResponseBody?): AppError {
        val raw = readBody(errorBody)
        return when (code) {
            401, 403 -> AppError.Unauthorized
            429 -> AppError.RateLimited
            in 500..599 -> AppError.Server(code, extractMessage(raw) ?: "Ошибка сервера ($code)")
            else -> AppError.Server(code, extractMessage(raw) ?: "Ошибка запроса ($code)")
        }
    }

    fun mapPairingError(code: Int, errorBody: ResponseBody?): AppError {
        if (code == 429) return AppError.RateLimited
        val raw = readBody(errorBody)
        val fields = parseDrfErrors(raw)
        return when {
            fields.containsKey("code") -> AppError.PairingCodeInvalid
            fields.containsKey("device_id") -> AppError.DeviceAlreadyRegistered
            code == 401 || code == 403 -> AppError.Unauthorized
            else -> AppError.Server(code, extractMessage(raw) ?: "Ошибка запроса ($code)")
        }
    }

    private fun readBody(errorBody: ResponseBody?): String {
        return try {
            errorBody?.string().orEmpty()
        } catch (_: Exception) {
            ""
        }
    }

    private fun extractMessage(raw: String): String? {
        if (raw.isBlank()) return null
        val map = parseObject(raw) ?: return null
        map["detail"]?.let { return firstMessage(it) }
        map["code"]?.let { return firstMessage(it) }
        return map.values.firstOrNull()?.let { firstMessage(it) }
    }

    private fun parseDrfErrors(raw: String): Map<String, String> {
        val map = parseObject(raw) ?: return emptyMap()
        return buildMap {
            map.forEach { (key, value) ->
                firstMessage(value)?.let { put(key, it) }
            }
        }
    }

    private fun parseObject(raw: String): Map<String, Any?>? {
        return try {
            mapAdapter.fromJson(raw)
        } catch (_: Exception) {
            null
        }
    }

    private fun firstMessage(value: Any?): String? {
        return when (value) {
            null -> null
            is String -> value.ifBlank { null }
            is List<*> -> value.firstOrNull()?.toString()?.ifBlank { null }
            else -> value.toString().ifBlank { null }
        }
    }
}
