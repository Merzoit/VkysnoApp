package ru.vkysno.app.feature.pairing

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import ru.vkysno.app.core.work.HeartbeatCoordinator
import ru.vkysno.app.domain.model.RegisteredDevice
import ru.vkysno.app.domain.repository.DeviceRepository
import ru.vkysno.app.domain.repository.Result
import javax.inject.Inject

data class PairingUiState(
    val code: String = "",
    val deviceName: String = "",
    val isSubmitting: Boolean = false,
    val errorMessage: String? = null,
    val pairedDevice: RegisteredDevice? = null,
)

@HiltViewModel
class PairingViewModel @Inject constructor(
    private val deviceRepository: DeviceRepository,
    private val heartbeatCoordinator: HeartbeatCoordinator,
) : ViewModel() {

    private val _state = MutableStateFlow(PairingUiState())
    val state: StateFlow<PairingUiState> = _state.asStateFlow()

    fun onCodeChange(value: String) {
        _state.update {
            it.copy(code = value.uppercase(), errorMessage = null)
        }
    }

    fun onNameChange(value: String) {
        _state.update {
            it.copy(deviceName = value, errorMessage = null)
        }
    }

    fun submit() {
        val current = _state.value
        if (current.code.isBlank()) {
            _state.update { it.copy(errorMessage = "Введите код pairing") }
            return
        }
        if (current.deviceName.isBlank()) {
            _state.update { it.copy(errorMessage = "Введите название устройства") }
            return
        }
        viewModelScope.launch {
            _state.update { it.copy(isSubmitting = true, errorMessage = null) }
            when (
                val result = deviceRepository.pairDevice(
                    code = current.code,
                    deviceName = current.deviceName,
                )
            ) {
                is Result.Success -> {
                    heartbeatCoordinator.ensureScheduled()
                    _state.update {
                        it.copy(
                            isSubmitting = false,
                            pairedDevice = result.data,
                            errorMessage = null,
                        )
                    }
                }
                is Result.Failure -> {
                    _state.update {
                        it.copy(
                            isSubmitting = false,
                            pairedDevice = null,
                            errorMessage = result.error.toUserMessage(),
                        )
                    }
                }
            }
        }
    }
}
