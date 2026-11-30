package ru.vkysno.app.data.remote

import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.vkysno.app.domain.model.AppError
import java.net.SocketTimeoutException
import java.net.UnknownHostException

class NetworkErrorMapperTest {

    private val mapper = NetworkErrorMapper(
        Moshi.Builder().addLast(KotlinJsonAdapterFactory()).build(),
    )

    @Test
    fun `maps timeout and unreachable`() {
        assertTrue(mapper.fromThrowable(SocketTimeoutException()) is AppError.Timeout)
        assertTrue(mapper.fromThrowable(UnknownHostException()) is AppError.ServerUnreachable)
    }

    @Test
    fun `maps invalid pairing code from DRF body`() {
        val body = """{"code":["Invalid or unavailable pairing code."]}"""
            .toResponseBody("application/json".toMediaType())
        val error = mapper.mapPairingError(400, body)
        assertTrue(error is AppError.PairingCodeInvalid)
    }

    @Test
    fun `maps already registered device`() {
        val body = """{"device_id":["Device is already registered."]}"""
            .toResponseBody("application/json".toMediaType())
        val error = mapper.mapPairingError(400, body)
        assertTrue(error is AppError.DeviceAlreadyRegistered)
    }

    @Test
    fun `maps rate limit`() {
        assertTrue(mapper.mapPairingError(429, null) is AppError.RateLimited)
    }

    @Test
    fun `maps unauthorized`() {
        assertTrue(mapper.fromHttp(401, null) is AppError.Unauthorized)
        assertTrue(mapper.fromHttp(403, null) is AppError.Unauthorized)
    }
}
