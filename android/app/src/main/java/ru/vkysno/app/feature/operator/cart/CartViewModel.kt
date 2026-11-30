package ru.vkysno.app.feature.operator.cart

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import ru.vkysno.app.domain.model.CartSnapshot
import ru.vkysno.app.feature.operator.OperatorSession
import javax.inject.Inject

data class CartUiState(
    val cart: CartSnapshot = CartSnapshot(),
)

@HiltViewModel
class CartViewModel @Inject constructor(
    private val operatorSession: OperatorSession,
) : ViewModel() {

    val state: StateFlow<CartUiState> = operatorSession.cart
        .map { CartUiState(it) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), CartUiState())

    fun increase(productId: String) = operatorSession.increase(productId)
    fun decrease(productId: String) = operatorSession.decrease(productId)
    fun remove(productId: String) = operatorSession.remove(productId)
}
