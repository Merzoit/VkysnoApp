package ru.vkysno.app.data.remote

import com.squareup.moshi.JsonAdapter
import com.squareup.moshi.Moshi
import com.squareup.moshi.Types
import okhttp3.ResponseBody
import ru.vkysno.app.data.remote.dto.DomainErrorEnvelopeDto
import ru.vkysno.app.domain.model.AppError
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class NetworkErrorMapper @Inject constructor(
    private val moshi: Moshi,
) {
    private val mapAdapter: JsonAdapter<Map<String, Any?>> =
        moshi.adapter(Types.newParameterizedType(Map::class.java, String::class.java, Any::class.java))
    private val domainAdapter: JsonAdapter<DomainErrorEnvelopeDto> =
        moshi.adapter(DomainErrorEnvelopeDto::class.java)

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
        val domain = parseDomainError(raw)
        return when (code) {
            401, 403 -> AppError.Unauthorized
            429 -> AppError.RateLimited
            409 -> AppError.Conflict(
                code = domain?.code ?: "CONFLICT",
                message = domain?.message ?: extractMessage(raw) ?: "Конфликт запроса (409)",
            )
            400 -> AppError.Validation(
                message = domain?.message ?: extractMessage(raw) ?: "Некорректный запрос (400)",
                code = domain?.code,
            )
            404 -> AppError.Server(404, domain?.message ?: extractMessage(raw) ?: "Не найдено (404)")
            in 500..599 -> AppError.Server(code, domain?.message ?: extractMessage(raw) ?: "Ошибка сервера ($code)")
            else -> AppError.Server(code, domain?.message ?: extractMessage(raw) ?: "Ошибка запроса ($code)")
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
            else -> fromHttp(code, null).let { fallback ->
                if (fallback is AppError.Server) {
                    AppError.Server(code, extractMessage(raw) ?: fallback.message)
                } else {
                    fallback
                }
            }
        }
    }

    private fun parseDomainError(raw: String): ru.vkysno.app.data.remote.dto.DomainErrorBodyDto? {
        if (raw.isBlank()) return null
        return try {
            domainAdapter.fromJson(raw)?.error
        } catch (_: Exception) {
            null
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
        parseDomainError(raw)?.message?.let { return it }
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
