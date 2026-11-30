package ru.vkysno.app.domain.repository

import kotlinx.coroutines.flow.Flow

data class UserSession(
    val username: String,
    val role: String,
)

interface AuthRepository {
    val session: Flow<UserSession?>
    val isLoggedIn: Flow<Boolean>

    suspend fun login(username: String, password: String): Result<UserSession>
    suspend fun loginKitchen(username: String, password: String): Result<UserSession>
    suspend fun logout()
}
