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
import ru.vkysno.app.domain.operator.OperatorConfirmPaymentUseCase
import ru.vkysno.app.domain.operator.OperatorConfirmResult
import ru.vkysno.app.domain.operator.OperatorCreateOrderUseCase
import ru.vkysno.app.domain.operator.OperatorCreateResult
import ru.vkysno.app.feature.operator.OperatorSession
import ru.vkysno.app.feature.operator.OperatorSessionRestorer
import javax.inject.Inject

enum class RecoveryUiKind {
    None,
    /** Local durable save; waiting for send / server ack. */
    AwaitingSync,
    FinalFailure,
    /** HTTP outcome unknown — retry identical payload. */
    UnknownOutcome,
    IdempotencyConflict,
}

data class PaymentUiState(
    val previewTotalKopecks: Long = 0,
    val serverTotalKopecks: Long? = null,
    val orderNumber: Long? = null,
    val orderUuid: String? = null,
    val orderCreated: Boolean = false,
    val awaitingSync: Boolean = false,
    val awaitingPaymentSync: Boolean = false,
    val createConflict: Boolean = false,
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
    /** Payment only after server-confirmed create (SYNCED). */
    val canConfirmPayment: Boolean
        get() = orderCreated &&
            !awaitingSync &&
            !createConflict &&
            orderNumber != null &&
            !isBusy &&
            paymentRecovery != RecoveryUiKind.IdempotencyConflict
}

@HiltViewModel
class PaymentViewModel @Inject constructor(
    private val createOrderUseCase: OperatorCreateOrderUseCase,
    private val confirmPaymentUseCase: OperatorConfirmPaymentUseCase,
    private val operatorSession: OperatorSession,
    private val sessionRestorer: OperatorSessionRestorer,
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
            pending?.awaitingSync == true -> RecoveryUiKind.AwaitingSync
            pending?.createConflict == true -> RecoveryUiKind.FinalFailure
            else -> loc.createRecovery
        }
        val paymentRecovery = when {
            pending?.paymentIdempotencyConflict == true -> RecoveryUiKind.IdempotencyConflict
            pending?.unknownPaymentResult == true -> RecoveryUiKind.UnknownOutcome
            pending?.awaitingPaymentSync == true -> RecoveryUiKind.AwaitingSync
            else -> loc.paymentRecovery
        }
        PaymentUiState(
            previewTotalKopecks = frozenPreview,
            serverTotalKopecks = created?.totalKopecks,
            orderNumber = created?.number,
            orderUuid = pending?.orderId,
            orderCreated = pending?.isOrderCreated == true,
            awaitingSync = pending?.awaitingSync == true,
            awaitingPaymentSync = pending?.awaitingPaymentSync == true,
            createConflict = pending?.createConflict == true,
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

    init {
        viewModelScope.launch {
            sessionRestorer.hydrateIfNeeded()
        }
    }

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

    /**
     * Unified create: Room LocalOrder + Outbox, then SyncEngine.flush().
     * Does not call confirm-payment.
     */
    fun createOrder() {
        if (state.value.orderCreated && !state.value.awaitingSync &&
            state.value.createRecovery != RecoveryUiKind.UnknownOutcome
        ) {
            return
        }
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
            when (val outcome = createOrderUseCase.execute(draft)) {
                is OperatorCreateResult.Synced -> {
                    operatorSession.markCreateSuccess(outcome.summary)
                    local.update {
                        it.copy(
                            isCreating = false,
                            createRecovery = RecoveryUiKind.None,
                            errorMessage = null,
                        )
                    }
                }
                is OperatorCreateResult.AwaitingSync -> {
                    operatorSession.markLocalCreateAwaitingSync(
                        orderId = outcome.orderUuid,
                        previewTotalKopecks = outcome.previewTotalKopecks,
                    )
                    local.update {
                        it.copy(
                            isCreating = false,
                            createRecovery = RecoveryUiKind.AwaitingSync,
                            errorMessage = "Заказ сохранён локально и ожидает синхронизации. " +
                                "Локальный id: ${outcome.orderUuid}",
                        )
                    }
                }
                is OperatorCreateResult.UnknownResult -> {
                    operatorSession.markCreateUnknown()
                    local.update {
                        it.copy(
                            isCreating = false,
                            createRecovery = RecoveryUiKind.UnknownOutcome,
                            errorMessage = outcome.message,
                        )
                    }
                }
                is OperatorCreateResult.Conflict -> {
                    operatorSession.markLocalCreateConflict(outcome.message)
                    local.update {
                        it.copy(
                            isCreating = false,
                            createRecovery = if (outcome.message.contains("IDEMPOTENCY")) {
                                RecoveryUiKind.IdempotencyConflict
                            } else {
                                RecoveryUiKind.FinalFailure
                            },
                            errorMessage = outcome.message,
                        )
                    }
                }
                is OperatorCreateResult.Failed -> handleCreateFailure(outcome.error)
            }
        }
    }

    /**
     * Durable payment confirm via Outbox after SYNCED create.
     * Requires explicit operator checkbox; never runs automatically after create.
     */
    fun confirmPayment() {
        val ui = state.value
        if (!ui.orderCreated || ui.awaitingSync || ui.orderNumber == null) {
            local.update {
                it.copy(
                    errorMessage = when {
                        ui.awaitingSync -> "Дождитесь синхронизации заказа с сервером"
                        else -> "Сначала создайте заказ"
                    },
                )
            }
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
            when (
                val paid = confirmPaymentUseCase.execute(
                    draft = draft,
                    createOperationId = pending.createOperationId,
                )
            ) {
                is OperatorConfirmResult.Confirmed -> {
                    operatorSession.markPaymentSuccess(paid.summary)
                    local.update {
                        it.copy(
                            isConfirmingPayment = false,
                            completedOrder = paid.summary,
                            paymentRecovery = RecoveryUiKind.None,
                        )
                    }
                }
                is OperatorConfirmResult.AwaitingSync -> {
                    operatorSession.markPaymentAwaitingSync()
                    local.update {
                        it.copy(
                            isConfirmingPayment = false,
                            paymentRecovery = RecoveryUiKind.AwaitingSync,
                            errorMessage = "Подтверждение оплаты сохранено и ожидает синхронизации.",
                        )
                    }
                }
                is OperatorConfirmResult.UnknownResult -> {
                    operatorSession.markPaymentUnknown()
                    local.update {
                        it.copy(
                            isConfirmingPayment = false,
                            paymentRecovery = RecoveryUiKind.UnknownOutcome,
                            errorMessage = paid.message,
                        )
                    }
                }
                is OperatorConfirmResult.Conflict -> {
                    operatorSession.markPaymentIdempotencyConflict()
                    local.update {
                        it.copy(
                            isConfirmingPayment = false,
                            paymentRecovery = RecoveryUiKind.IdempotencyConflict,
                            errorMessage = paid.message,
                        )
                    }
                }
                is OperatorConfirmResult.Failed -> handlePaymentFailure(paid.error)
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
