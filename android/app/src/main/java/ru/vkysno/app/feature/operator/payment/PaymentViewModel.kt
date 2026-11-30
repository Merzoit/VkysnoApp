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
import ru.vkysno.app.domain.model.OrderSummary
import ru.vkysno.app.domain.repository.OrderRepository
import ru.vkysno.app.domain.repository.Result
import ru.vkysno.app.feature.operator.OperatorSession
import javax.inject.Inject

data class PaymentUiState(
    val previewTotalKopecks: Long = 0,
    val serverTotalKopecks: Long? = null,
    val orderNumber: Long? = null,
    val orderCreated: Boolean = false,
    val totalsMismatch: Boolean = false,
    val paymentMethod: String = "CASH_EXTERNAL",
    val paymentReference: String = "",
    val paymentFieldsEditable: Boolean = true,
    val paymentConfirmedCheckbox: Boolean = false,
    val isCreating: Boolean = false,
    val isConfirmingPayment: Boolean = false,
    val errorMessage: String? = null,
    val unknownCreateResult: Boolean = false,
    val unknownPaymentResult: Boolean = false,
    val completedOrder: OrderSummary? = null,
) {
    val isBusy: Boolean get() = isCreating || isConfirmingPayment
    val canConfirmPayment: Boolean get() = orderCreated && !isBusy
}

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
        val frozenPreview = pending?.previewTotalKopecks ?: cart.totalKopecks
        val created = pending?.createdOrder
        PaymentUiState(
            previewTotalKopecks = frozenPreview,
            serverTotalKopecks = created?.totalKopecks,
            orderNumber = created?.number,
            orderCreated = created != null,
            totalsMismatch = pending?.totalsMismatch == true,
            paymentMethod = pending?.paymentMethod ?: loc.paymentMethod,
            paymentReference = pending?.paymentReference ?: loc.paymentReference,
            paymentFieldsEditable = pending?.isPaymentStarted != true,
            paymentConfirmedCheckbox = loc.confirmed,
            isCreating = loc.isCreating,
            isConfirmingPayment = loc.isConfirmingPayment,
            errorMessage = loc.errorMessage,
            unknownCreateResult = pending?.unknownCreateResult == true || loc.unknownCreateResult,
            unknownPaymentResult = pending?.unknownPaymentResult == true || loc.unknownPaymentResult,
            completedOrder = loc.completedOrder,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), PaymentUiState())

    fun onPaymentMethodChange(value: String) {
        if (!operatorSession.canEditPaymentFields()) return
        local.update { it.copy(paymentMethod = value, errorMessage = null) }
    }

    fun onPaymentReferenceChange(value: String) {
        if (!operatorSession.canEditPaymentFields()) return
        local.update { it.copy(paymentReference = value, errorMessage = null) }
    }

    fun onConfirmedChange(value: Boolean) {
        local.update { it.copy(confirmed = value, errorMessage = null) }
    }

    /** First user action: create order only. Does not call confirm-payment. */
    fun createOrder() {
        if (state.value.orderCreated) return
        viewModelScope.launch {
            local.update {
                it.copy(isCreating = true, errorMessage = null, unknownCreateResult = false)
            }
            val pending = operatorSession.beginCheckoutIfNeeded()
            if (pending == null) {
                local.update {
                    it.copy(isCreating = false, errorMessage = "Корзина пуста")
                }
                return@launch
            }
            val draft = pending.toCreateDraft()
            when (val created = orderRepository.createOrder(draft)) {
                is Result.Success -> {
                    operatorSession.markCreateSuccess(created.data)
                    local.update {
                        it.copy(
                            isCreating = false,
                            unknownCreateResult = false,
                            errorMessage = null,
                        )
                    }
                }
                is Result.Failure -> {
                    if (created.error is AppError.Network || created.error is AppError.Timeout) {
                        operatorSession.markCreateUnknown()
                        local.update {
                            it.copy(
                                isCreating = false,
                                unknownCreateResult = true,
                                errorMessage = "Результат создания заказа неизвестен. " +
                                    "Повторите тот же запрос без смены операции.",
                            )
                        }
                    } else {
                        local.update {
                            it.copy(
                                isCreating = false,
                                errorMessage = created.error.toUserMessage(),
                            )
                        }
                    }
                }
            }
        }
    }

    /**
     * Second user action: confirm payment for an already created order.
     * Requires explicit operator checkbox; never runs automatically after create.
     */
    fun confirmPayment() {
        val ui = state.value
        if (!ui.orderCreated) {
            local.update { it.copy(errorMessage = "Сначала создайте заказ") }
            return
        }
        if (!ui.paymentConfirmedCheckbox) {
            local.update {
                it.copy(errorMessage = "Подтвердите, что заказ уже оплачен")
            }
            return
        }
        val method = ui.paymentMethod.trim()
        if (method.isBlank()) {
            local.update { it.copy(errorMessage = "Укажите способ оплаты") }
            return
        }
        viewModelScope.launch {
            local.update {
                it.copy(isConfirmingPayment = true, errorMessage = null, unknownPaymentResult = false)
            }
            val pending = operatorSession.beginPaymentIfNeeded(
                paymentMethod = method,
                paymentReference = ui.paymentReference.trim(),
            )
            if (pending == null) {
                local.update {
                    it.copy(
                        isConfirmingPayment = false,
                        errorMessage = "Нет созданного заказа для подтверждения оплаты",
                    )
                }
                return@launch
            }
            val draft = pending.toPaymentDraft()
            when (val paid = orderRepository.confirmPayment(draft)) {
                is Result.Success -> {
                    operatorSession.markPaymentSuccess(paid.data)
                    local.update {
                        it.copy(
                            isConfirmingPayment = false,
                            completedOrder = paid.data,
                            unknownPaymentResult = false,
                        )
                    }
                }
                is Result.Failure -> {
                    if (paid.error is AppError.Network || paid.error is AppError.Timeout) {
                        operatorSession.markPaymentUnknown()
                        local.update {
                            it.copy(
                                isConfirmingPayment = false,
                                unknownPaymentResult = true,
                                errorMessage = "Результат подтверждения оплаты неизвестен. " +
                                    "Повторите тот же запрос.",
                            )
                        }
                    } else {
                        local.update {
                            it.copy(
                                isConfirmingPayment = false,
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
        val isCreating: Boolean = false,
        val isConfirmingPayment: Boolean = false,
        val errorMessage: String? = null,
        val unknownCreateResult: Boolean = false,
        val unknownPaymentResult: Boolean = false,
        val completedOrder: OrderSummary? = null,
    )
}
