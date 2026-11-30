package ru.vkysno.app.data.remote

import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.vkysno.app.data.remote.dto.PairDeviceRequestDto
import ru.vkysno.app.data.remote.dto.PairDeviceResponseDto

class PairingDtoTest {

    private val moshi = Moshi.Builder()
        .addLast(KotlinJsonAdapterFactory())
        .build()

    @Test
    fun `pairing request serializes expected fields without device token`() {
        val adapter = moshi.adapter(PairDeviceRequestDto::class.java)
        val json = adapter.toJson(
            PairDeviceRequestDto(
                code = "AB12-CD34",
                deviceId = "11111111-1111-1111-1111-111111111111",
                name = "Kitchen Hot 1",
                appVersion = "1.0.0",
                meta = emptyMap(),
            ),
        )
        assertTrue(json.contains("\"code\":\"AB12-CD34\""))
        assertTrue(json.contains("\"device_id\""))
        assertTrue(json.contains("\"app_version\":\"1.0.0\""))
        assertFalse(json.contains("device_token"))
        assertFalse(json.contains("deviceToken"))
    }

    @Test
    fun `pairing response parses device and token fields`() {
        val adapter = moshi.adapter(PairDeviceResponseDto::class.java)
        val json = """
            {
              "device": {
                "id": "11111111-1111-1111-1111-111111111111",
                "name": "Kitchen Hot 1",
                "device_type": "KITCHEN",
                "role": "KITCHEN",
                "kitchen_station_code": "HOT",
                "is_active": true,
                "registered_at": "2026-01-01T00:00:00Z",
                "last_seen_at": null,
                "app_version": "1.0.0",
                "token_revoked_at": null
              },
              "device_token": "one-time-secret"
            }
        """.trimIndent()
        val parsed = adapter.fromJson(json)!!
        assertEquals("KITCHEN", parsed.device.deviceType)
        assertEquals("KITCHEN", parsed.device.role)
        assertEquals("HOT", parsed.device.kitchenStationCode)
        assertEquals("one-time-secret", parsed.deviceToken)
    }
}
