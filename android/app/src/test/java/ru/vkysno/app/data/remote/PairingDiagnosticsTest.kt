package ru.vkysno.app.data.remote

import com.squareup.moshi.JsonDataException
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
import java.io.IOException
import java.net.SocketTimeoutException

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
    fun redact_nested_device_token() {
        val raw = """{"device":{"device_token":"NESTED-SECRET","name":"Tablet"}}"""
        val redacted = diagnostics.redactSensitiveJson(raw)
        assertFalse(redacted.contains("NESTED-SECRET"))
        assertTrue(redacted.contains("Tablet"))
        assertTrue(redacted.contains("***"))
    }

    @Test
    fun redact_nested_access_and_refresh() {
        val raw = """{"auth":{"access":"A-SECRET","refresh":"R-SECRET"},"ok":true}"""
        val redacted = diagnostics.redactSensitiveJson(raw)
        assertFalse(redacted.contains("A-SECRET"))
        assertFalse(redacted.contains("R-SECRET"))
        assertTrue(redacted.contains("***"))
    }

    @Test
    fun redact_secrets_inside_arrays() {
        val raw = """{"items":[{"token":"T1"},{"device_token":"T2"},{"name":"safe"}]}"""
        val redacted = diagnostics.redactSensitiveJson(raw)
        assertFalse(redacted.contains("T1"))
        assertFalse(redacted.contains("T2"))
        assertTrue(redacted.contains("safe"))
    }

    @Test
    fun redact_multiple_nesting_levels() {
        val raw =
            """{"a":{"b":{"c":{"access_token":"DEEP","meta":{"refresh_token":"DEEPER"}}}}}"""
        val redacted = diagnostics.redactSensitiveJson(raw)
        assertFalse(redacted.contains("DEEP"))
        assertFalse(redacted.contains("DEEPER"))
        assertTrue(redacted.contains("***"))
    }

    @Test
    fun unparsed_body_does_not_echo_secrets() {
        val redacted = diagnostics.redactSensitiveJson("not-json-but-maybe-AB12-CD34-token")
        assertTrue(redacted.startsWith("<non-json"))
        assertFalse(redacted.contains("AB12-CD34"))
    }

    @Test
    fun drf_pairing_code_error_still_visible() {
        val raw = """{"code":["Invalid or unavailable pairing code."]}"""
        val redacted = diagnostics.redactSensitiveJson(raw)
        assertTrue(redacted.contains("Invalid or unavailable pairing code."))
        assertEquals(
            "Invalid or unavailable pairing code.",
            diagnostics.extractStructuredCode(redacted),
        )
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
        val retrofitResponse = Response.error<Any>(json.toResponseBody(media), raw)

        val peeked = diagnostics.peekSafeBody(retrofitResponse)
        assertNotNull(peeked.body)
        assertTrue(peeked.body!!.contains("Invalid or unavailable"))

        val mapper = NetworkErrorMapper(moshi)
        val error = mapper.mapPairingError(retrofitResponse.code(), retrofitResponse.errorBody())
        assertTrue(error is ru.vkysno.app.domain.model.AppError.PairingCodeInvalid)
    }

    @Test
    fun serialization_vs_network_classification() {
        assertTrue(PairingDiagnostics.isSerializationFailure(JsonDataException("bad")))
        assertTrue(
            PairingDiagnostics.isSerializationFailure(
                RuntimeException(JsonDataException("wrapped")),
            ),
        )
        assertFalse(PairingDiagnostics.isSerializationFailure(SocketTimeoutException("t")))
        assertFalse(PairingDiagnostics.isSerializationFailure(IOException("network")))
    }
}
