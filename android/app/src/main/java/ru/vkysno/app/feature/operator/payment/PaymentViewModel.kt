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
import ru.vkysno.app.domain.model.OrderSummary
import ru.vkysno.app.domain.operator.CheckoutErrorClassifier
import ru.vkysno.app.domain.operator.OperationErrorKind
import ru.vkysno.app.domain.repository.OrderRepository
import ru.vkysno.app.domain.repository.Result
import ru.vkysno.app.feature.operator.OperatorSession
import javax.inject.Inject

enum class RecoveryUiKind {
    None,
    FinalFailure,
    UnknownOutcome,
    IdempotencyConflict,
}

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
    val createRecovery: RecoveryUiKind = RecoveryUiKind.None,
    val paymentRecovery: RecoveryUiKind = RecoveryUiKind.None,
    val completedOrder: OrderSummary? = null,
) {
    val isBusy: Boolean get() = isCreating || isConfirmingPayment
    val unknownCreateResult: Boolean get() = createRecovery == RecoveryUiKind.UnknownOutcome
    val unknownPaymentResult: Boolean get() = paymentRecovery == RecoveryUiKind.UnknownOutcome
    val canCreateOrder: Boolean
        get() = !orderCreated && !isBusy && createRecovery != RecoveryUiKind.IdempotencyConflict
    val canConfirmPayment: Boolean
        get() = orderCreated &&
            !isBusy &&
            paymentRecovery != RecoveryUiKind.IdempotencyConflict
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
        val createRecovery = when {
            pending?.createIdempotencyConflict == true -> RecoveryUiKind.IdempotencyConflict
            pending?.unknownCreateResult == true -> RecoveryUiKind.UnknownOutcome
            else -> loc.createRecovery
        }
        val paymentRecovery = when {
            pending?.paymentIdempotencyConflict == true -> RecoveryUiKind.IdempotencyConflict
            pending?.unknownPaymentResult == true -> RecoveryUiKind.UnknownOutcome
            else -> loc.paymentRecovery
        }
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
            createRecovery = createRecovery,
            paymentRecovery = paymentRecovery,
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
        if (state.value.createRecovery == RecoveryUiKind.IdempotencyConflict) return
        viewModelScope.launch {
            local.update {
                it.copy(
                    isCreating = true,
                    errorMessage = null,
                    createRecovery = RecoveryUiKind.None,
                )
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
                            createRecovery = RecoveryUiKind.None,
                            errorMessage = null,
                        )
                    }
                }
                is Result.Failure -> handleCreateFailure(created.error)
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
        if (ui.paymentRecovery == RecoveryUiKind.IdempotencyConflict) return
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
                it.copy(
                    isConfirmingPayment = true,
                    errorMessage = null,
                    paymentRecovery = RecoveryUiKind.None,
                )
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
                            paymentRecovery = RecoveryUiKind.None,
                        )
                    }
                }
                is Result.Failure -> handlePaymentFailure(paid.error)
            }
        }
    }

    private fun handleCreateFailure(error: ru.vkysno.app.domain.model.AppError) {
        val kind = CheckoutErrorClassifier.classifyCreate(error)
        val message = CheckoutErrorClassifier.userMessage(
            kind,
            error,
            CheckoutErrorClassifier.Phase.Create,
        )
        when (kind) {
            OperationErrorKind.FinalFailure -> {
                operatorSession.abortCreateKeepCart()
                local.update {
                    it.copy(
                        isCreating = false,
                        createRecovery = RecoveryUiKind.FinalFailure,
                        errorMessage = message,
                    )
                }
            }
            OperationErrorKind.UnknownOutcome -> {
                operatorSession.markCreateUnknown()
                local.update {
                    it.copy(
                        isCreating = false,
                        createRecovery = RecoveryUiKind.UnknownOutcome,
                        errorMessage = message,
                    )
                }
            }
            OperationErrorKind.IdempotencyConflict -> {
                operatorSession.markCreateIdempotencyConflict()
                local.update {
                    it.copy(
                        isCreating = false,
                        createRecovery = RecoveryUiKind.IdempotencyConflict,
                        errorMessage = message,
                    )
                }
            }
        }
    }

    private fun handlePaymentFailure(error: ru.vkysno.app.domain.model.AppError) {
        val kind = CheckoutErrorClassifier.classifyPayment(error)
        val message = CheckoutErrorClassifier.userMessage(
            kind,
            error,
            CheckoutErrorClassifier.Phase.Payment,
        )
        when (kind) {
            OperationErrorKind.FinalFailure -> {
                val lastMethod = operatorSession.pending.value?.paymentMethod
                    ?: local.value.paymentMethod
                val lastReference = operatorSession.pending.value?.paymentReference
                    ?: local.value.paymentReference
                operatorSession.clearPaymentDraft()
                local.update {
                    it.copy(
                        isConfirmingPayment = false,
                        paymentRecovery = RecoveryUiKind.FinalFailure,
                        errorMessage = message,
                        // Keep last values editable so the operator can correct them.
                        paymentMethod = lastMethod,
                        paymentReference = lastReference,
                    )
                }
            }
            OperationErrorKind.UnknownOutcome -> {
                operatorSession.markPaymentUnknown()
                local.update {
                    it.copy(
                        isConfirmingPayment = false,
                        paymentRecovery = RecoveryUiKind.UnknownOutcome,
                        errorMessage = message,
                    )
                }
            }
            OperationErrorKind.IdempotencyConflict -> {
                operatorSession.markPaymentIdempotencyConflict()
                local.update {
                    it.copy(
                        isConfirmingPayment = false,
                        paymentRecovery = RecoveryUiKind.IdempotencyConflict,
                        errorMessage = message,
                    )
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
        val createRecovery: RecoveryUiKind = RecoveryUiKind.None,
        val paymentRecovery: RecoveryUiKind = RecoveryUiKind.None,
        val completedOrder: OrderSummary? = null,
    )
}
