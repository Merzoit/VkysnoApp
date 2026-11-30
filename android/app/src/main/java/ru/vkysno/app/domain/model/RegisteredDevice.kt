package ru.vkysno.app.domain.model

data class RegisteredDevice(
    val id: String,
    val name: String,
    val deviceType: String,
    val role: String,
    val kitchenStationCode: String?,
    val isActive: Boolean,
    val registeredAt: String?,
    val appVersion: String?,
)
