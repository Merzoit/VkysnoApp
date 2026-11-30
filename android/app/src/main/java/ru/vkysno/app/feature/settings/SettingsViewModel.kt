package ru.vkysno.app.feature.settings

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import ru.vkysno.app.core.network.ServerUrlValidator
import ru.vkysno.app.core.work.HeartbeatScheduler
import ru.vkysno.app.domain.repository.DeviceRepository
import ru.vkysno.app.domain.repository.Result
import javax.inject.Inject

data class SettingsUiState(
    val addressInput: String = "",
    val isChecking: Boolean = false,
    val message: String? = null,
    val isError: Boolean = false,
    val registrationCleared: Boolean = false,
)

@HiltViewModel
class SettingsViewModel @Inject constructor(
    private val deviceRepository: DeviceRepository,
    @ApplicationContext private val context: Context,
) : ViewModel() {

    private val local = MutableStateFlow(SettingsLocal())

    val state: StateFlow<SettingsUiState> = combine(
        deviceRepository.serverBaseUrl,
        local,
    ) { url, loc ->
        SettingsUiState(
            addressInput = loc.addressOverride ?: url.orEmpty(),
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
        local.update {
            it.copy(addressOverride = value, message = null, isError = false)
        }
    }

    fun saveAndCheck() {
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
            deviceRepository.saveServerBaseUrl(normalized)
            when (val result = deviceRepository.checkHealth()) {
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
    }

    fun clearRegistration() {
        viewModelScope.launch {
            HeartbeatScheduler.cancel(context)
            deviceRepository.clearRegistration()
            local.update {
                it.copy(registrationCleared = true, message = "Регистрация сброшена")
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
