package ru.vkysno.app.data.remote.dto

import com.squareup.moshi.Json
import com.squareup.moshi.JsonClass

@JsonClass(generateAdapter = true)
data class PairDeviceRequestDto(
    val code: String,
    @Json(name = "device_id") val deviceId: String,
    val name: String,
    @Json(name = "app_version") val appVersion: String,
    val meta: Map<String, String> = emptyMap(),
)

@JsonClass(generateAdapter = true)
data class PairDeviceResponseDto(
    val device: DeviceDto,
    @Json(name = "device_token") val deviceToken: String,
)

@JsonClass(generateAdapter = true)
data class DeviceDto(
    val id: String,
    val name: String,
    @Json(name = "device_type") val deviceType: String,
    val role: String,
    @Json(name = "kitchen_station_code") val kitchenStationCode: String? = null,
    @Json(name = "is_active") val isActive: Boolean? = null,
    @Json(name = "registered_at") val registeredAt: String? = null,
    @Json(name = "last_seen_at") val lastSeenAt: String? = null,
    @Json(name = "app_version") val appVersion: String? = null,
    @Json(name = "token_revoked_at") val tokenRevokedAt: String? = null,
)

@JsonClass(generateAdapter = true)
data class HeartbeatRequestDto(
    @Json(name = "app_version") val appVersion: String,
)

@JsonClass(generateAdapter = true)
data class ApiErrorDto(
    val detail: String? = null,
    val code: String? = null,
)
