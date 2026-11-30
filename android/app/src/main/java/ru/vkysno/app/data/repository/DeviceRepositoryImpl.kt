package ru.vkysno.app.data.repository

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import ru.vkysno.app.BuildConfig
import ru.vkysno.app.core.database.RegisteredDeviceDao
import ru.vkysno.app.core.database.RegisteredDeviceEntity
import ru.vkysno.app.core.datastore.AppPreferences
import ru.vkysno.app.core.security.SecureDeviceTokenStore
import ru.vkysno.app.core.security.TokenDecryptionException
import ru.vkysno.app.data.remote.NetworkErrorMapper
import ru.vkysno.app.data.remote.VkysnoApi
import ru.vkysno.app.data.remote.dto.DeviceDto
import ru.vkysno.app.data.remote.dto.HeartbeatRequestDto
import ru.vkysno.app.data.remote.dto.PairDeviceRequestDto
import ru.vkysno.app.domain.model.AppError
import ru.vkysno.app.domain.model.HealthStatus
import ru.vkysno.app.domain.model.RegisteredDevice
import ru.vkysno.app.domain.repository.DeviceRepository
import ru.vkysno.app.domain.repository.Result
import java.time.Instant
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class DeviceRepositoryImpl @Inject constructor(
    private val api: VkysnoApi,
    private val preferences: AppPreferences,
    private val tokenStore: SecureDeviceTokenStore,
    private val deviceDao: RegisteredDeviceDao,
    private val errorMapper: NetworkErrorMapper,
) : DeviceRepository {

    override val registeredDevice: Flow<RegisteredDevice?> =
        deviceDao.observe().map { it?.toDomain() }

    override val serverBaseUrl: Flow<String?> = preferences.serverBaseUrl

    override val lastHealthCheckAt: Flow<String?> = preferences.lastHealthCheckAt

    override val isPaired: Flow<Boolean> = tokenStore.hasToken

    override suspend fun saveServerBaseUrl(url: String) {
        preferences.setServerBaseUrl(url)
    }

    override suspend fun getOrCreateDeviceUuid(): String =
        preferences.getOrCreateDeviceUuid()

    override suspend fun checkHealth(): Result<HealthStatus> {
        return try {
            val response = api.health()
            if (!response.isSuccessful) {
                return Result.Failure(errorMapper.fromHttp(response.code(), response.errorBody()))
            }
            val body = response.body()
                ?: return Result.Failure(AppError.Unknown("Пустой ответ health"))
            val checkedAt = Instant.now().toString()
            preferences.setLastHealthCheckAt(checkedAt)
            Result.Success(
                HealthStatus(
                    status = body.status,
                    databaseOk = body.checks?.database,
                    redisOk = body.checks?.redis,
                    checkedAtIso = checkedAt,
                ),
            )
        } catch (t: Throwable) {
            Result.Failure(errorMapper.fromThrowable(t))
        }
    }

    override suspend fun pairDevice(code: String, deviceName: String): Result<RegisteredDevice> {
        val deviceId = preferences.getOrCreateDeviceUuid()
        val request = PairDeviceRequestDto(
            code = code.trim().uppercase(),
            deviceId = deviceId,
            name = deviceName.trim(),
            appVersion = BuildConfig.VERSION_NAME,
            meta = emptyMap(),
        )
        // Intentionally no device_token field on request DTO.
        return try {
            val response = api.pairDevice(request)
            if (!response.isSuccessful) {
                return Result.Failure(errorMapper.mapPairingError(response.code(), response.errorBody()))
            }
            val body = response.body()
                ?: return Result.Failure(AppError.Unknown("Пустой ответ pairing"))

            val token = body.deviceToken
            if (token.isBlank()) {
                return Result.Failure(AppError.Unknown("Сервер не вернул device token"))
            }

            try {
                tokenStore.saveToken(token)
            } catch (_: Throwable) {
                // Do not treat as success — server may have consumed the pairing code.
                return Result.Failure(AppError.TokenPersistFailed)
            }

            val entity = body.device.toEntity()
            deviceDao.upsert(entity)
            Result.Success(entity.toDomain())
        } catch (t: Throwable) {
            Result.Failure(errorMapper.fromThrowable(t))
        }
    }

    override suspend fun sendHeartbeat(): Result<Unit> {
        return try {
            val response = api.heartbeat(
                HeartbeatRequestDto(appVersion = BuildConfig.VERSION_NAME),
            )
            if (!response.isSuccessful) {
                return Result.Failure(errorMapper.fromHttp(response.code(), response.errorBody()))
            }
            preferences.setLastHealthCheckAt(Instant.now().toString())
            Result.Success(Unit)
        } catch (t: TokenDecryptionException) {
            Result.Failure(AppError.Unauthorized)
        } catch (t: Throwable) {
            Result.Failure(errorMapper.fromThrowable(t))
        }
    }

    override suspend fun clearRegistration() {
        deviceDao.clear()
        tokenStore.clear()
        preferences.clearRegistrationData()
    }

}

private fun RegisteredDeviceEntity.toDomain() = RegisteredDevice(
    id = id,
    name = name,
    deviceType = deviceType,
    role = role,
    kitchenStationCode = kitchenStationCode,
    isActive = isActive,
    registeredAt = registeredAt,
    appVersion = appVersion,
)

private fun DeviceDto.toEntity() = RegisteredDeviceEntity(
    id = id,
    name = name,
    deviceType = deviceType,
    role = role,
    kitchenStationCode = kitchenStationCode,
    isActive = isActive ?: true,
    registeredAt = registeredAt,
    appVersion = appVersion,
)
