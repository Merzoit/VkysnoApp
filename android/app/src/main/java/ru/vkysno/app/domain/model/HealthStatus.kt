package ru.vkysno.app.domain.model

data class HealthStatus(
    val status: String,
    val databaseOk: Boolean?,
    val redisOk: Boolean?,
    val checkedAtIso: String,
) {
    val isHealthy: Boolean
        get() = status.equals("ok", ignoreCase = true)
}
