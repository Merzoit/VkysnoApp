package ru.vkysno.app.data.repository

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import ru.vkysno.app.core.datastore.AppPreferences
import ru.vkysno.app.core.security.SecureUserTokenStore
import ru.vkysno.app.data.remote.NetworkErrorMapper
import ru.vkysno.app.data.remote.VkysnoApi
import ru.vkysno.app.data.remote.dto.LoginRequestDto
import ru.vkysno.app.domain.model.AppError
import ru.vkysno.app.domain.operator.OperatorAccess
import ru.vkysno.app.domain.repository.AuthRepository
import ru.vkysno.app.domain.repository.Result
import ru.vkysno.app.domain.repository.UserSession
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class AuthRepositoryImpl @Inject constructor(
    private val api: VkysnoApi,
    private val preferences: AppPreferences,
    private val userTokenStore: SecureUserTokenStore,
    private val errorMapper: NetworkErrorMapper,
) : AuthRepository {

    override val session: Flow<UserSession?> = combine(
        preferences.userUsername,
        preferences.userRole,
        userTokenStore.hasAccessToken,
    ) { username, role, hasToken ->
        if (hasToken && !username.isNullOrBlank() && !role.isNullOrBlank()) {
            UserSession(username = username, role = role)
        } else {
            null
        }
    }

    override val isLoggedIn: Flow<Boolean> = userTokenStore.hasAccessToken

    override suspend fun login(username: String, password: String): Result<UserSession> {
        return try {
            val response = api.login(LoginRequestDto(username = username.trim(), password = password))
            if (!response.isSuccessful) {
                return when (response.code()) {
                    401, 403 -> Result.Failure(AppError.LoginFailed)
                    else -> Result.Failure(errorMapper.fromHttp(response.code(), response.errorBody()))
                }
            }
            val body = response.body()
                ?: return Result.Failure(AppError.Unknown("Пустой ответ login"))
            if (!OperatorAccess.canUseOperatorApi(body.user.role)) {
                return Result.Failure(AppError.OperatorAccessDenied)
            }
            userTokenStore.saveAccessToken(body.access)
            preferences.setUserSession(role = body.user.role, username = body.user.username)
            Result.Success(UserSession(username = body.user.username, role = body.user.role))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.Failure(errorMapper.fromThrowable(e))
        }
    }

    override suspend fun logout() {
        try {
            userTokenStore.clear()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Still clear local session metadata.
        }
        preferences.clearUserSession()
    }
}
