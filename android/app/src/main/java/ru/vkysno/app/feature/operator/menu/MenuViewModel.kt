package ru.vkysno.app.feature.operator.menu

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
import ru.vkysno.app.domain.model.MenuCategory
import ru.vkysno.app.domain.model.MenuProduct
import ru.vkysno.app.domain.repository.MenuRepository
import ru.vkysno.app.domain.repository.Result
import ru.vkysno.app.feature.operator.OperatorSession
import javax.inject.Inject

data class MenuUiState(
    val isLoading: Boolean = false,
    val categories: List<MenuCategory> = emptyList(),
    val errorMessage: String? = null,
    val cartCount: Int = 0,
    val cartTotalKopecks: Long = 0,
)

@HiltViewModel
class MenuViewModel @Inject constructor(
    private val menuRepository: MenuRepository,
    private val operatorSession: OperatorSession,
) : ViewModel() {

    private val loadState = MutableStateFlow(LoadSlice())

    val state: StateFlow<MenuUiState> = combine(
        loadState,
        operatorSession.cart,
    ) { load, cart ->
        MenuUiState(
            isLoading = load.isLoading,
            categories = load.categories,
            errorMessage = load.errorMessage,
            cartCount = cart.lines.sumOf { it.quantity },
            cartTotalKopecks = cart.totalKopecks,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), MenuUiState(isLoading = true))

    init {
        refresh()
    }

    fun refresh() {
        viewModelScope.launch {
            loadState.update { it.copy(isLoading = true, errorMessage = null) }
            when (val result = menuRepository.loadMenu()) {
                is Result.Success -> {
                    loadState.update {
                        it.copy(
                            isLoading = false,
                            categories = result.data,
                            errorMessage = null,
                        )
                    }
                }
                is Result.Failure -> {
                    loadState.update {
                        it.copy(
                            isLoading = false,
                            errorMessage = result.error.toUserMessage(),
                        )
                    }
                }
            }
        }
    }

    fun addToCart(product: MenuProduct) {
        if (!product.isSellable) return
        if (operatorSession.isCartLocked()) return
        operatorSession.addProduct(product)
    }

    private data class LoadSlice(
        val isLoading: Boolean = false,
        val categories: List<MenuCategory> = emptyList(),
        val errorMessage: String? = null,
    )
}
