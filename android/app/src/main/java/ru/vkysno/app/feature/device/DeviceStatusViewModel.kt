package ru.vkysno.app.feature.device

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
import ru.vkysno.app.core.work.HeartbeatScheduler
import ru.vkysno.app.domain.model.RegisteredDevice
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
)

@HiltViewModel
class DeviceStatusViewModel @Inject constructor(
    private val deviceRepository: DeviceRepository,
    @ApplicationContext private val context: Context,
) : ViewModel() {

    private val refreshState = MutableStateFlow(
        RefreshSlice(isRefreshing = false, connectionLabel = "Не проверено", errorMessage = null),
    )

    val state: StateFlow<DeviceStatusUiState> = combine(
        deviceRepository.registeredDevice,
        deviceRepository.serverBaseUrl,
        deviceRepository.lastHealthCheckAt,
        refreshState,
    ) { device, url, lastCheck, refresh ->
        DeviceStatusUiState(
            device = device,
            serverUrl = url,
            lastCheckAt = lastCheck,
            connectionLabel = refresh.connectionLabel,
            isRefreshing = refresh.isRefreshing,
            errorMessage = refresh.errorMessage,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = DeviceStatusUiState(),
    )

    init {
        HeartbeatScheduler.enqueue(context)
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
                    // Soft heartbeat after successful health — non-blocking follow-up.
                    deviceRepository.sendHeartbeat()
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
