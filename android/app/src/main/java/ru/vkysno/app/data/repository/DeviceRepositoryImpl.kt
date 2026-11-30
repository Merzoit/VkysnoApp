package ru.vkysno.app.data.repository

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import ru.vkysno.app.BuildConfig
import ru.vkysno.app.core.database.RegisteredDeviceDao
import ru.vkysno.app.core.database.RegisteredDeviceEntity
import ru.vkysno.app.core.datastore.AppPreferences
import ru.vkysno.app.core.network.ServerUrlValidator
import ru.vkysno.app.core.security.SecureDeviceTokenStore
import ru.vkysno.app.core.security.SecureUserTokenStore
import ru.vkysno.app.core.security.TokenDecryptionException
import ru.vkysno.app.data.remote.NetworkErrorMapper
import ru.vkysno.app.data.remote.PairingDiagnostics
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
    private val userTokenStore: SecureUserTokenStore,
    private val deviceDao: RegisteredDeviceDao,
    private val errorMapper: NetworkErrorMapper,
    private val pairingDiagnostics: PairingDiagnostics,
) : DeviceRepository {

    override val registeredDevice: Flow<RegisteredDevice?> =
        deviceDao.observe().map { it?.toDomain() }

    override val serverBaseUrl: Flow<String?> = preferences.serverBaseUrl

    override val lastHealthCheckAt: Flow<String?> = preferences.lastHealthCheckAt

    override val isPaired: Flow<Boolean> = combine(
        tokenStore.hasToken,
        deviceDao.observe(),
    ) { hasToken, device -> hasToken && device != null }

    override val isAuthRevoked: Flow<Boolean> = preferences.deviceAuthRevoked

    override suspend fun saveServerBaseUrl(url: String): Result<Unit> {
        val validation = ServerUrlValidator.validateAndNormalize(url)
        if (!validation.isValid || validation.normalizedUrl == null) {
            return Result.Failure(
                AppError.InsecureServerUrl(
                    validation.errorMessage ?: "Некорректный адрес сервера",
                ),
            )
        }
        val normalized = validation.normalizedUrl
        val current = preferences.serverBaseUrl.first()
        val paired = isPaired.first()
        if (paired && !current.isNullOrBlank() && current != normalized) {
            return Result.Failure(AppError.ServerUrlChangeRequiresReset)
        }
        preferences.setServerBaseUrl(normalized)
        return Result.Success(Unit)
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
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.Failure(errorMapper.fromThrowable(e))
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
                // peekBody before errorBody() so Retrofit mapping still works.
                pairingDiagnostics.logHttpFailure(response)
                return Result.Failure(errorMapper.mapPairingError(response.code(), response.errorBody()))
            }
            val body = response.body()
                ?: return Result.Failure(AppError.Unknown("Пустой ответ pairing"))

            val token = body.deviceToken
            if (token.isBlank()) {
                return Result.Failure(AppError.Unknown("Сервер не вернул device token"))
            }

            val entity = body.device.toEntity()
            try {
                tokenStore.saveToken(token)
                deviceDao.upsert(entity)
                preferences.setDeviceAuthRevoked(false)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Compensating cleanup — never leave isPaired=true without a snapshot.
                clearAfterFailedPersist()
                return Result.Failure(AppError.TokenPersistFailed)
            }

            // Success path intentionally does not log token / response body.
            Result.Success(entity.toDomain())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (PairingDiagnostics.isSerializationFailure(e)) {
                pairingDiagnostics.logSerializationFailure(e)
            } else {
                pairingDiagnostics.logNetworkFailure(e)
            }
            Result.Failure(errorMapper.fromThrowable(e))
        }
    }

    override suspend fun sendHeartbeat(): Result<Unit> {
        if (preferences.deviceAuthRevoked.first()) {
            return Result.Failure(AppError.Unauthorized)
        }
        return try {
            val response = api.heartbeat(
                HeartbeatRequestDto(appVersion = BuildConfig.VERSION_NAME),
            )
            if (!response.isSuccessful) {
                val error = errorMapper.fromHttp(response.code(), response.errorBody())
                if (error is AppError.Unauthorized) {
                    markAuthRevoked()
                }
                return Result.Failure(error)
            }
            preferences.setLastHealthCheckAt(Instant.now().toString())
            Result.Success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (_: TokenDecryptionException) {
            markAuthRevoked()
            Result.Failure(AppError.Unauthorized)
        } catch (e: Exception) {
            Result.Failure(errorMapper.fromThrowable(e))
        }
    }

    override suspend fun clearRegistration(): Result<Unit> {
        val failures = mutableListOf<String>()

        try {
            deviceDao.clear()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failures += "room: ${e.javaClass.simpleName}"
        }

        try {
            tokenStore.clear()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failures += "token: ${e.javaClass.simpleName}"
        }

        try {
            userTokenStore.clear()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failures += "userToken: ${e.javaClass.simpleName}"
        }

        try {
            preferences.clearRegistrationData()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failures += "prefs: ${e.javaClass.simpleName}"
        }

        return if (failures.isEmpty()) {
            Result.Success(Unit)
        } else {
            Result.Failure(
                AppError.RegistrationClearFailed(failures.joinToString("; ")),
            )
        }
    }

    override suspend fun reconcileLocalRegistration() {
        val hasToken = tokenStore.hasToken.first()
        val device = deviceDao.get()
        if (hasToken xor (device != null)) {
            // Incomplete pairing leftovers — wipe secrets and snapshot, keep server URL.
            val clearResult = clearRegistration()
            if (clearResult is Result.Failure) {
                throw IllegalStateException(clearResult.error.toUserMessage())
            }
        }
    }

    override suspend fun markAuthRevoked() {
        preferences.setDeviceAuthRevoked(true)
    }

    private suspend fun clearAfterFailedPersist() {
        try {
            tokenStore.clear()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Best-effort cleanup of the other store continues below.
        }
        try {
            deviceDao.clear()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Best-effort; caller still reports TokenPersistFailed.
        }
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
