package ru.vkysno.app.feature.operator.cart

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import ru.vkysno.app.domain.model.CartSnapshot
import ru.vkysno.app.feature.operator.OperatorSession
import javax.inject.Inject

data class CartUiState(
    val cart: CartSnapshot = CartSnapshot(),
    val cartLocked: Boolean = false,
    val lockMessage: String? = null,
)

@HiltViewModel
class CartViewModel @Inject constructor(
    private val operatorSession: OperatorSession,
) : ViewModel() {

    val state: StateFlow<CartUiState> = combine(
        operatorSession.cart,
        operatorSession.pending,
    ) { cart, pending ->
        val locked = pending != null
        CartUiState(
            cart = if (locked) pending!!.frozenCart else cart,
            cartLocked = locked,
            lockMessage = if (locked) {
                "Корзина заморожена: оформление заказа уже начато. " +
                    "Изменения недоступны до завершения или сброса операции."
            } else {
                null
            },
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), CartUiState())

    fun increase(productId: String) {
        operatorSession.increase(productId)
    }

    fun decrease(productId: String) {
        operatorSession.decrease(productId)
    }

    fun remove(productId: String) {
        operatorSession.remove(productId)
    }
}
