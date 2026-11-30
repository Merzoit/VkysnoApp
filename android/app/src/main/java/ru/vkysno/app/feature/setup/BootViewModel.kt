package ru.vkysno.app.feature.setup

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import ru.vkysno.app.domain.repository.DeviceRepository
import javax.inject.Inject

enum class BootDestination {
    Loading,
    ServerSetup,
    Pairing,
    DeviceStatus,
}

@HiltViewModel
class BootViewModel @Inject constructor(
    private val deviceRepository: DeviceRepository,
) : ViewModel() {

    init {
        viewModelScope.launch {
            deviceRepository.reconcileLocalRegistration()
        }
    }

    val state: StateFlow<BootDestination> = combine(
        deviceRepository.serverBaseUrl,
        deviceRepository.isPaired,
    ) { url, paired ->
        when {
            url.isNullOrBlank() -> BootDestination.ServerSetup
            paired -> BootDestination.DeviceStatus
            else -> BootDestination.Pairing
        }
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = BootDestination.Loading,
    )
}
