package ru.vkysno.app.data.remote.dto

import com.squareup.moshi.Json
import com.squareup.moshi.JsonClass

@JsonClass(generateAdapter = true)
data class LoginRequestDto(
    val username: String,
    val password: String,
)

@JsonClass(generateAdapter = true)
data class LoginResponseDto(
    val access: String,
    val refresh: String,
    val user: AuthUserDto,
)

@JsonClass(generateAdapter = true)
data class AuthUserDto(
    val id: String,
    val username: String,
    @Json(name = "full_name") val fullName: String? = null,
    val role: String,
    @Json(name = "is_active") val isActive: Boolean = true,
)
