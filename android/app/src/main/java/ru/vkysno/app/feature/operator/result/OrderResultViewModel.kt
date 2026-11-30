package ru.vkysno.app.feature.operator.result

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import ru.vkysno.app.domain.model.OrderSummary
import ru.vkysno.app.feature.operator.OperatorSession
import javax.inject.Inject

@HiltViewModel
class OrderResultViewModel @Inject constructor(
    private val operatorSession: OperatorSession,
) : ViewModel() {
    val order: StateFlow<OrderSummary?> = operatorSession.lastResult
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    fun prepareNewOrder() {
        operatorSession.resetForNewOrder()
    }
}
