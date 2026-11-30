package ru.vkysno.app.data.remote.dto

import com.squareup.moshi.Json
import com.squareup.moshi.JsonClass

@JsonClass(generateAdapter = true)
data class HealthResponseDto(
    val status: String,
    val checks: HealthChecksDto? = null,
)

@JsonClass(generateAdapter = true)
data class HealthChecksDto(
    val database: Boolean? = null,
    val redis: Boolean? = null,
)
