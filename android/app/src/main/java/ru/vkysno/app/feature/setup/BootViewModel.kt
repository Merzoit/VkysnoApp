package ru.vkysno.app.feature.setup

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import ru.vkysno.app.core.work.SyncCoordinator
import ru.vkysno.app.domain.repository.DeviceRepository
import javax.inject.Inject

enum class BootDestination {
    Loading,
    ServerSetup,
    Pairing,
    DeviceStatus,
    Error,
}

data class BootUiState(
    val destination: BootDestination = BootDestination.Loading,
    val errorMessage: String? = null,
)

@HiltViewModel
class BootViewModel @Inject constructor(
    private val deviceRepository: DeviceRepository,
    private val syncCoordinator: SyncCoordinator,
) : ViewModel() {

    private val reconciliation = MutableStateFlow(ReconciliationState())

    val state: StateFlow<BootUiState> = combine(
        reconciliation,
        deviceRepository.serverBaseUrl,
        deviceRepository.isPaired,
    ) { recon, url, paired ->
        when {
            recon.failed -> BootUiState(
                destination = BootDestination.Error,
                errorMessage = recon.errorMessage
                    ?: "Не удалось проверить локальную регистрацию",
            )
            !recon.completed -> BootUiState(destination = BootDestination.Loading)
            url.isNullOrBlank() -> BootUiState(destination = BootDestination.ServerSetup)
            paired -> BootUiState(destination = BootDestination.DeviceStatus)
            else -> BootUiState(destination = BootDestination.Pairing)
        }
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = BootUiState(destination = BootDestination.Loading),
    )

    init {
        runReconciliation()
    }

    fun retryReconciliation() {
        runReconciliation()
    }

    private fun runReconciliation() {
        viewModelScope.launch {
            reconciliation.update {
                ReconciliationState(completed = false, failed = false, errorMessage = null)
            }
            try {
                deviceRepository.reconcileLocalRegistration()
                // Restore Outbox push after process death / device reboot (WorkManager + cold start).
                syncCoordinator.ensurePendingSyncOnAppStart()
                reconciliation.update {
                    ReconciliationState(completed = true, failed = false, errorMessage = null)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                reconciliation.update {
                    ReconciliationState(
                        completed = false,
                        failed = true,
                        errorMessage = e.message
                            ?: "Не удалось проверить локальную регистрацию",
                    )
                }
            }
        }
    }

    private data class ReconciliationState(
        val completed: Boolean = false,
        val failed: Boolean = false,
        val errorMessage: String? = null,
    )
}
