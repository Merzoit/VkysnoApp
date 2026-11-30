package ru.vkysno.app.data.remote

import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Response

class PairingDiagnosticsTest {

    private val moshi = Moshi.Builder().addLast(KotlinJsonAdapterFactory()).build()
    private val diagnostics = PairingDiagnostics(moshi)

    @Test
    fun redact_masks_device_token_keeps_error_fields() {
        val raw = """{"code":["Invalid or unavailable pairing code."],"device_token":"SECRET"}"""
        val redacted = diagnostics.redactSensitiveJson(raw)
        assertFalse(redacted.contains("SECRET"))
        assertTrue(redacted.contains("Invalid or unavailable pairing code."))
        assertTrue(redacted.contains("***"))
    }

    @Test
    fun peekBody_doesNotConsume_errorBody_for_mapper() {
        val json = """{"code":["Invalid or unavailable pairing code."]}"""
        val media = "application/json".toMediaType()
        val raw = okhttp3.Response.Builder()
            .request(Request.Builder().url("http://192.168.1.10:8000/api/v1/devices/pair/").build())
            .protocol(Protocol.HTTP_1_1)
            .code(400)
            .message("Bad Request")
            .body(json.toResponseBody(media))
            .build()
        // Separate ResponseBody instance from raw — mirrors real OkHttp/Retrofit split.
        val retrofitResponse = Response.error<Any>(json.toResponseBody(media), raw)

        val peeked = diagnostics.peekSafeBody(retrofitResponse)
        assertNotNull(peeked.body)
        assertTrue(peeked.body!!.contains("Invalid or unavailable"))

        // Retrofit errorBody still readable after peek.
        val mapper = NetworkErrorMapper(moshi)
        val error = mapper.mapPairingError(retrofitResponse.code(), retrofitResponse.errorBody())
        assertTrue(error is ru.vkysno.app.domain.model.AppError.PairingCodeInvalid)
    }

    @Test
    fun extractStructuredCode_from_drf_field_errors() {
        val body = """{"code":["Invalid or unavailable pairing code."]}"""
        val code = diagnostics.extractStructuredCode(body)
        assertEquals("Invalid or unavailable pairing code.", code)
    }

    @Test
    fun unparsed_body_does_not_echo_secrets() {
        val redacted = diagnostics.redactSensitiveJson("not-json-but-maybe-AB12-CD34-token")
        assertTrue(redacted.startsWith("<non-json"))
        assertFalse(redacted.contains("AB12-CD34"))
    }
}
