package ru.vkysno.app.core.database

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * Non-secret local snapshot of the paired device (role/type from server).
 * Device Token is never stored here.
 */
@Entity(tableName = "registered_device")
data class RegisteredDeviceEntity(
    @PrimaryKey val id: String,
    val name: String,
    val deviceType: String,
    val role: String,
    val kitchenStationCode: String?,
    val isActive: Boolean,
    val registeredAt: String?,
    val appVersion: String?,
)
