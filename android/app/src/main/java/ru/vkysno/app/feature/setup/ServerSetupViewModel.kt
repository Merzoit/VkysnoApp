package ru.vkysno.app.feature.setup

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import ru.vkysno.app.core.network.ServerUrlValidator
import ru.vkysno.app.domain.model.HealthStatus
import ru.vkysno.app.domain.repository.DeviceRepository
import ru.vkysno.app.domain.repository.Result
import javax.inject.Inject

data class ServerSetupUiState(
    val addressInput: String = "",
    val isChecking: Boolean = false,
    val validationError: String? = null,
    val health: HealthStatus? = null,
    val errorMessage: String? = null,
    val connected: Boolean = false,
)

@HiltViewModel
class ServerSetupViewModel @Inject constructor(
    private val deviceRepository: DeviceRepository,
) : ViewModel() {

    private val _state = MutableStateFlow(ServerSetupUiState())
    val state: StateFlow<ServerSetupUiState> = _state.asStateFlow()

    init {
        viewModelScope.launch {
            deviceRepository.serverBaseUrl.collect { url ->
                if (!url.isNullOrBlank() && _state.value.addressInput.isBlank()) {
                    _state.update { it.copy(addressInput = url) }
                }
            }
        }
    }

    fun onAddressChange(value: String) {
        _state.update {
            it.copy(
                addressInput = value,
                validationError = null,
                errorMessage = null,
                health = null,
                connected = false,
            )
        }
    }

    fun checkConnection() {
        val validation = ServerUrlValidator.validateAndNormalize(_state.value.addressInput)
        if (!validation.isValid || validation.normalizedUrl == null) {
            _state.update {
                it.copy(validationError = validation.errorMessage, connected = false)
            }
            return
        }
        val normalized = validation.normalizedUrl
        viewModelScope.launch {
            _state.update {
                it.copy(
                    isChecking = true,
                    validationError = null,
                    errorMessage = null,
                    health = null,
                    connected = false,
                    addressInput = normalized,
                )
            }
            when (val save = deviceRepository.saveServerBaseUrl(normalized)) {
                is Result.Failure -> {
                    _state.update {
                        it.copy(
                            isChecking = false,
                            connected = false,
                            errorMessage = save.error.toUserMessage(),
                        )
                    }
                    return@launch
                }
                is Result.Success -> Unit
            }
            when (val result = deviceRepository.checkHealth()) {
                is Result.Success -> {
                    _state.update {
                        it.copy(
                            isChecking = false,
                            health = result.data,
                            connected = result.data.isHealthy,
                            errorMessage = if (!result.data.isHealthy) {
                                buildDegradedMessage(result.data)
                            } else {
                                null
                            },
                        )
                    }
                }
                is Result.Failure -> {
                    _state.update {
                        it.copy(
                            isChecking = false,
                            connected = false,
                            errorMessage = result.error.toUserMessage(),
                        )
                    }
                }
            }
        }
    }

    private fun buildDegradedMessage(health: HealthStatus): String {
        val parts = buildList {
            if (health.databaseOk == false) add("PostgreSQL")
            if (health.redisOk == false) add("Redis")
        }
        return if (parts.isEmpty()) {
            "Сервер ответил статусом «${health.status}»"
        } else {
            "Сервер доступен, но недоступны: ${parts.joinToString(", ")}"
        }
    }
}
