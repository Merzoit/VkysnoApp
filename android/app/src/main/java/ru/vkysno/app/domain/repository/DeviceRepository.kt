package ru.vkysno.app.domain.repository

import kotlinx.coroutines.flow.Flow
import ru.vkysno.app.domain.model.AppError
import ru.vkysno.app.domain.model.HealthStatus
import ru.vkysno.app.domain.model.RegisteredDevice

sealed class Result<out T> {
    data class Success<T>(val data: T) : Result<T>()
    data class Failure(val error: AppError) : Result<Nothing>()
}

interface DeviceRepository {
    val registeredDevice: Flow<RegisteredDevice?>
    val serverBaseUrl: Flow<String?>
    val lastHealthCheckAt: Flow<String?>
    /** True only when encrypted token and Room device snapshot are both present. */
    val isPaired: Flow<Boolean>
    val isAuthRevoked: Flow<Boolean>

    suspend fun saveServerBaseUrl(url: String): Result<Unit>
    suspend fun checkHealth(): Result<HealthStatus>
    suspend fun pairDevice(code: String, deviceName: String): Result<RegisteredDevice>
    suspend fun sendHeartbeat(): Result<Unit>
    /** Clears Room, Device Token/Keystore and registration prefs independently; keeps server URL. */
    suspend fun clearRegistration(): Result<Unit>
    suspend fun getOrCreateDeviceUuid(): String
    /** Removes inconsistent local state (token without snapshot or vice versa). */
    suspend fun reconcileLocalRegistration()
    suspend fun markAuthRevoked()
}
