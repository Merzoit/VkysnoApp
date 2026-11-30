package ru.vkysno.app.feature.device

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
import ru.vkysno.app.core.work.HeartbeatCoordinator
import ru.vkysno.app.domain.model.AppError
import ru.vkysno.app.domain.model.RegisteredDevice
import ru.vkysno.app.domain.kitchen.KitchenAccess
import ru.vkysno.app.domain.operator.OperatorAccess
import ru.vkysno.app.domain.repository.DeviceRepository
import ru.vkysno.app.domain.repository.Result
import javax.inject.Inject

data class DeviceStatusUiState(
    val device: RegisteredDevice? = null,
    val serverUrl: String? = null,
    val lastCheckAt: String? = null,
    val connectionLabel: String = "Не проверено",
    val isRefreshing: Boolean = false,
    val errorMessage: String? = null,
    val authRevoked: Boolean = false,
    val canOpenOperator: Boolean = false,
    val operatorDenialMessage: String = "",
    val canOpenKitchen: Boolean = false,
    val kitchenDenialMessage: String = "",
)

@HiltViewModel
class DeviceStatusViewModel @Inject constructor(
    private val deviceRepository: DeviceRepository,
    private val heartbeatCoordinator: HeartbeatCoordinator,
) : ViewModel() {

    private val refreshState = MutableStateFlow(
        RefreshSlice(isRefreshing = false, connectionLabel = "Не проверено", errorMessage = null),
    )

    val state: StateFlow<DeviceStatusUiState> = combine(
        deviceRepository.registeredDevice,
        deviceRepository.serverBaseUrl,
        deviceRepository.lastHealthCheckAt,
        deviceRepository.isAuthRevoked,
        refreshState,
    ) { device, url, lastCheck, revoked, refresh ->
        DeviceStatusUiState(
            device = device,
            serverUrl = url,
            lastCheckAt = lastCheck,
            connectionLabel = if (revoked) "Требуется повторная регистрация" else refresh.connectionLabel,
            isRefreshing = refresh.isRefreshing,
            errorMessage = if (revoked) {
                AppError.Unauthorized.toUserMessage()
            } else {
                refresh.errorMessage
            },
            authRevoked = revoked,
            canOpenOperator = OperatorAccess.canOpenOperatorUi(device),
            operatorDenialMessage = OperatorAccess.denialMessage(device),
            canOpenKitchen = KitchenAccess.canOpenKitchenUi(device),
            kitchenDenialMessage = KitchenAccess.denialMessage(device),
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = DeviceStatusUiState(),
    )

    init {
        // KEEP policy — safe on every launch of a paired device screen.
        heartbeatCoordinator.ensureScheduled()
        refreshConnection()
    }

    fun refreshConnection() {
        viewModelScope.launch {
            refreshState.update {
                it.copy(isRefreshing = true, errorMessage = null)
            }
            when (val health = deviceRepository.checkHealth()) {
                is Result.Success -> {
                    val label = if (health.data.isHealthy) "Онлайн" else "Деградировано"
                    refreshState.update {
                        it.copy(
                            isRefreshing = false,
                            connectionLabel = label,
                            errorMessage = if (!health.data.isHealthy) {
                                "Сервер ответил: ${health.data.status}"
                            } else {
                                null
                            },
                        )
                    }
                    when (val beat = deviceRepository.sendHeartbeat()) {
                        is Result.Failure -> {
                            if (beat.error is AppError.Unauthorized) {
                                heartbeatCoordinator.cancel()
                            }
                        }
                        is Result.Success -> Unit
                    }
                }
                is Result.Failure -> {
                    refreshState.update {
                        it.copy(
                            isRefreshing = false,
                            connectionLabel = "Нет соединения",
                            errorMessage = health.error.toUserMessage(),
                        )
                    }
                }
            }
        }
    }

    private data class RefreshSlice(
        val isRefreshing: Boolean,
        val connectionLabel: String,
        val errorMessage: String?,
    )
}
