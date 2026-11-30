package ru.vkysno.app.feature.operator.payment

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
import ru.vkysno.app.domain.model.AppError
import ru.vkysno.app.domain.model.ConfirmPaymentDraft
import ru.vkysno.app.domain.model.CreateOrderDraft
import ru.vkysno.app.domain.model.CreateOrderItemDraft
import ru.vkysno.app.domain.model.OrderSummary
import ru.vkysno.app.domain.repository.OrderRepository
import ru.vkysno.app.domain.repository.Result
import ru.vkysno.app.feature.operator.OperatorSession
import javax.inject.Inject

data class PaymentUiState(
    val previewTotalKopecks: Long = 0,
    val serverTotalKopecks: Long? = null,
    val orderNumber: Long? = null,
    val paymentMethod: String = "CASH_EXTERNAL",
    val paymentReference: String = "",
    val paymentConfirmedCheckbox: Boolean = false,
    val isSubmitting: Boolean = false,
    val errorMessage: String? = null,
    val unknownResult: Boolean = false,
    val completedOrder: OrderSummary? = null,
)

@HiltViewModel
class PaymentViewModel @Inject constructor(
    private val orderRepository: OrderRepository,
    private val operatorSession: OperatorSession,
) : ViewModel() {

    private val local = MutableStateFlow(LocalSlice())

    val state: StateFlow<PaymentUiState> = combine(
        operatorSession.cart,
        operatorSession.pending,
        local,
    ) { cart, pending, loc ->
        PaymentUiState(
            previewTotalKopecks = cart.totalKopecks,
            serverTotalKopecks = pending?.createdOrder?.totalKopecks ?: loc.serverTotal,
            orderNumber = pending?.createdOrder?.number ?: loc.orderNumber,
            paymentMethod = loc.paymentMethod,
            paymentReference = loc.paymentReference,
            paymentConfirmedCheckbox = loc.confirmed,
            isSubmitting = loc.isSubmitting,
            errorMessage = loc.errorMessage,
            unknownResult = pending?.unknownCreateResult == true ||
                pending?.unknownPaymentResult == true ||
                loc.unknownResult,
            completedOrder = loc.completedOrder,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), PaymentUiState())

    fun onPaymentMethodChange(value: String) {
        local.update { it.copy(paymentMethod = value, errorMessage = null) }
    }

    fun onPaymentReferenceChange(value: String) {
        local.update { it.copy(paymentReference = value, errorMessage = null) }
    }

    fun onConfirmedChange(value: Boolean) {
        local.update { it.copy(confirmed = value, errorMessage = null) }
    }

    fun submit() {
        val ui = state.value
        if (!ui.paymentConfirmedCheckbox) {
            local.update {
                it.copy(errorMessage = "Подтвердите, что заказ уже оплачен")
            }
            return
        }
        if (ui.paymentMethod.isBlank()) {
            local.update { it.copy(errorMessage = "Укажите способ оплаты") }
            return
        }
        viewModelScope.launch {
            local.update { it.copy(isSubmitting = true, errorMessage = null) }
            val pending = operatorSession.beginCheckoutIfNeeded()
            if (pending.unknownCreateResult && pending.createdOrder == null) {
                // Retry create with the same ids — do not mint a new operation.
            }

            val order = pending.createdOrder ?: run {
                val cart = operatorSession.cart.value
                if (cart.isEmpty) {
                    local.update {
                        it.copy(isSubmitting = false, errorMessage = "Корзина пуста")
                    }
                    return@launch
                }
                val draft = CreateOrderDraft(
                    orderId = pending.orderId,
                    operationId = pending.createOperationId,
                    menuVersion = cart.menuVersion,
                    comment = "",
                    items = cart.lines.map { line ->
                        CreateOrderItemDraft(
                            itemId = line.itemId,
                            productId = line.productId,
                            quantity = line.quantity,
                            comment = "",
                            productName = line.productName,
                            unitPriceKopecks = line.unitPriceKopecks,
                            kitchenStationCode = line.kitchenStationCode,
                            menuVersion = line.menuVersion,
                        )
                    },
                )
                when (val created = orderRepository.createOrder(draft)) {
                    is Result.Success -> {
                        operatorSession.markCreateSuccess(created.data)
                        local.update {
                            it.copy(
                                serverTotal = created.data.totalKopecks,
                                orderNumber = created.data.number,
                            )
                        }
                        created.data
                    }
                    is Result.Failure -> {
                        if (created.error is AppError.Network || created.error is AppError.Timeout) {
                            operatorSession.markCreateUnknown()
                            local.update {
                                it.copy(
                                    isSubmitting = false,
                                    unknownResult = true,
                                    errorMessage = "Результат создания заказа неизвестен. " +
                                        "Повторите тот же запрос без смены операции.",
                                )
                            }
                        } else {
                            local.update {
                                it.copy(
                                    isSubmitting = false,
                                    errorMessage = created.error.toUserMessage(),
                                )
                            }
                        }
                        return@launch
                    }
                }
            }

            val paymentOp = operatorSession.ensurePaymentOperationId()
            when (
                val paid = orderRepository.confirmPayment(
                    ConfirmPaymentDraft(
                        orderId = order.id,
                        operationId = paymentOp,
                        paymentMethod = local.value.paymentMethod.trim(),
                        paymentReference = local.value.paymentReference.trim(),
                    ),
                )
            ) {
                is Result.Success -> {
                    operatorSession.markPaymentSuccess(paid.data)
                    local.update {
                        it.copy(
                            isSubmitting = false,
                            completedOrder = paid.data,
                            unknownResult = false,
                        )
                    }
                }
                is Result.Failure -> {
                    if (paid.error is AppError.Network || paid.error is AppError.Timeout) {
                        operatorSession.markPaymentUnknown()
                        local.update {
                            it.copy(
                                isSubmitting = false,
                                unknownResult = true,
                                errorMessage = "Результат подтверждения оплаты неизвестен. " +
                                    "Повторите тот же запрос.",
                            )
                        }
                    } else {
                        local.update {
                            it.copy(
                                isSubmitting = false,
                                errorMessage = paid.error.toUserMessage(),
                            )
                        }
                    }
                }
            }
        }
    }

    private data class LocalSlice(
        val paymentMethod: String = "CASH_EXTERNAL",
        val paymentReference: String = "",
        val confirmed: Boolean = false,
        val isSubmitting: Boolean = false,
        val errorMessage: String? = null,
        val unknownResult: Boolean = false,
        val serverTotal: Long? = null,
        val orderNumber: Long? = null,
        val completedOrder: OrderSummary? = null,
    )
}
