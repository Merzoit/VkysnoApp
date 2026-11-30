package ru.vkysno.app.feature.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import ru.vkysno.app.core.network.ServerUrlValidator
import ru.vkysno.app.core.work.HeartbeatCoordinator
import ru.vkysno.app.domain.model.HealthStatus
import ru.vkysno.app.domain.repository.DeviceRepository
import ru.vkysno.app.domain.repository.Result
import javax.inject.Inject

data class SettingsUiState(
    val addressInput: String = "",
    val isPaired: Boolean = false,
    val isChecking: Boolean = false,
    val message: String? = null,
    val isError: Boolean = false,
    val registrationCleared: Boolean = false,
)

@HiltViewModel
class SettingsViewModel @Inject constructor(
    private val deviceRepository: DeviceRepository,
    private val heartbeatCoordinator: HeartbeatCoordinator,
) : ViewModel() {

    private val local = MutableStateFlow(SettingsLocal())

    val state: StateFlow<SettingsUiState> = combine(
        deviceRepository.serverBaseUrl,
        deviceRepository.isPaired,
        local,
    ) { url, paired, loc ->
        SettingsUiState(
            addressInput = loc.addressOverride ?: url.orEmpty(),
            isPaired = paired,
            isChecking = loc.isChecking,
            message = loc.message,
            isError = loc.isError,
            registrationCleared = loc.registrationCleared,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = SettingsUiState(),
    )

    fun onAddressChange(value: String) {
        if (state.value.isPaired) return
        local.update {
            it.copy(addressOverride = value, message = null, isError = false)
        }
    }

    fun saveAndCheck() {
        if (state.value.isPaired) {
            checkCurrentServer()
            return
        }
        val validation = ServerUrlValidator.validateAndNormalize(state.value.addressInput)
        if (!validation.isValid || validation.normalizedUrl == null) {
            local.update {
                it.copy(
                    message = validation.errorMessage,
                    isError = true,
                )
            }
            return
        }
        val normalized = validation.normalizedUrl
        viewModelScope.launch {
            local.update {
                it.copy(
                    isChecking = true,
                    addressOverride = normalized,
                    message = null,
                    isError = false,
                )
            }
            when (val save = deviceRepository.saveServerBaseUrl(normalized)) {
                is Result.Failure -> {
                    local.update {
                        it.copy(
                            isChecking = false,
                            message = save.error.toUserMessage(),
                            isError = true,
                        )
                    }
                    return@launch
                }
                is Result.Success -> Unit
            }
            publishHealthResult(deviceRepository.checkHealth())
        }
    }

    fun checkCurrentServer() {
        viewModelScope.launch {
            local.update { it.copy(isChecking = true, message = null, isError = false) }
            publishHealthResult(deviceRepository.checkHealth())
        }
    }

    fun clearRegistration() {
        viewModelScope.launch {
            heartbeatCoordinator.cancel()
            when (val result = deviceRepository.clearRegistration()) {
                is Result.Success -> {
                    local.update {
                        it.copy(
                            registrationCleared = true,
                            message = "Регистрация сброшена. Теперь можно изменить адрес сервера.",
                            isError = false,
                            addressOverride = null,
                        )
                    }
                }
                is Result.Failure -> {
                    local.update {
                        it.copy(
                            registrationCleared = false,
                            message = result.error.toUserMessage(),
                            isError = true,
                        )
                    }
                }
            }
        }
    }

    private fun publishHealthResult(result: Result<HealthStatus>) {
        when (result) {
            is Result.Success -> {
                local.update {
                    it.copy(
                        isChecking = false,
                        message = if (result.data.isHealthy) {
                            "Соединение успешно (${result.data.status})"
                        } else {
                            "Сервер ответил: ${result.data.status}"
                        },
                        isError = !result.data.isHealthy,
                    )
                }
            }
            is Result.Failure -> {
                local.update {
                    it.copy(
                        isChecking = false,
                        message = result.error.toUserMessage(),
                        isError = true,
                    )
                }
            }
        }
    }

    private data class SettingsLocal(
        val addressOverride: String? = null,
        val isChecking: Boolean = false,
        val message: String? = null,
        val isError: Boolean = false,
        val registrationCleared: Boolean = false,
    )
}
