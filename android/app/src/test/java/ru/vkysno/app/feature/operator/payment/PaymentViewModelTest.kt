package ru.vkysno.app.feature.operator.payment

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import ru.vkysno.app.core.database.LocalOrderSyncStatus
import ru.vkysno.app.domain.model.AppError
import ru.vkysno.app.domain.model.ConfirmPaymentDraft
import ru.vkysno.app.domain.model.CreateOrderDraft
import ru.vkysno.app.domain.model.MenuProduct
import ru.vkysno.app.domain.model.OrderSummary
import ru.vkysno.app.domain.operator.OperatorConfirmPaymentUseCase
import ru.vkysno.app.domain.operator.OperatorConfirmResult
import ru.vkysno.app.domain.operator.OperatorCreateOrderUseCase
import ru.vkysno.app.domain.operator.OperatorCreateResult
import ru.vkysno.app.feature.operator.OperatorSession
import ru.vkysno.app.feature.operator.OperatorSessionRestorer

@OptIn(ExperimentalCoroutinesApi::class)
class PaymentViewModelTest {

    private val dispatcher = StandardTestDispatcher()
    private lateinit var createUseCase: OperatorCreateOrderUseCase
    private lateinit var confirmUseCase: OperatorConfirmPaymentUseCase
    private lateinit var restorer: OperatorSessionRestorer
    private lateinit var session: OperatorSession
    private lateinit var vm: PaymentViewModel

    private fun product(price: Long = 10000) = MenuProduct(
        id = "p1",
        categoryId = "c1",
        name = "Soup",
        description = "",
        priceKopecks = price,
        kitchenStationCode = "HOT",
        sortOrder = 0,
        isActive = true,
        isAvailable = true,
        version = 1,
    )

    private fun order(
        id: String,
        total: Long,
        payment: String = "UNPAID",
    ) = OrderSummary(
        id = id,
        number = 7,
        paymentStatus = payment,
        cookingStatus = "NEW",
        subtotalKopecks = total,
        discountTotalKopecks = 0,
        totalKopecks = total,
        paymentMethod = if (payment == "PAID") "CASH_EXTERNAL" else null,
        comment = "",
    )

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        createUseCase = mockk()
        confirmUseCase = mockk()
        restorer = mockk(relaxed = true)
        session = OperatorSession()
        session.addProduct(product(10000))
        vm = PaymentViewModel(createUseCase, confirmUseCase, session, restorer)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun kotlinx.coroutines.test.TestScope.subscribeState() {
        backgroundScope.launch { vm.state.collect { } }
        advanceUntilIdle()
    }

    @Test
    fun `createOrder does not call confirmPayment`() = runTest(dispatcher) {
        subscribeState()
        coEvery { createUseCase.execute(any()) } answers {
            val draft = firstArg<CreateOrderDraft>()
            OperatorCreateResult.Synced(order(draft.orderId, total = 10000))
        }
        vm.createOrder()
        advanceUntilIdle()
        coVerify(exactly = 1) { createUseCase.execute(any()) }
        coVerify(exactly = 0) { confirmUseCase.execute(any(), any()) }
        assertTrue(vm.state.value.orderCreated)
        assertNull(vm.state.value.completedOrder)
    }

    @Test
    fun `confirmPayment unavailable until create succeeds`() = runTest(dispatcher) {
        subscribeState()
        assertFalse(vm.state.value.canConfirmPayment)
        vm.confirmPayment()
        advanceUntilIdle()
        coVerify(exactly = 0) { confirmUseCase.execute(any(), any()) }
        assertEquals("Сначала создайте заказ", vm.state.value.errorMessage)
    }

    @Test
    fun `confirmPayment unavailable while awaiting sync`() = runTest(dispatcher) {
        subscribeState()
        coEvery { createUseCase.execute(any()) } answers {
            val draft = firstArg<CreateOrderDraft>()
            OperatorCreateResult.AwaitingSync(
                orderUuid = draft.orderId,
                createOperationId = draft.operationId,
                previewTotalKopecks = 10000,
                syncStatus = LocalOrderSyncStatus.PENDING_SYNC,
            )
        }
        vm.createOrder()
        advanceUntilIdle()
        assertTrue(vm.state.value.awaitingSync)
        assertEquals(RecoveryUiKind.AwaitingSync, vm.state.value.createRecovery)
        assertFalse(vm.state.value.canConfirmPayment)
        vm.confirmPayment()
        advanceUntilIdle()
        assertTrue(vm.state.value.errorMessage!!.contains("синхронизац", ignoreCase = true))
        coVerify(exactly = 0) { confirmUseCase.execute(any(), any()) }
    }

    @Test
    fun `ui distinguishes awaiting sync from unknown result`() = runTest(dispatcher) {
        subscribeState()
        coEvery { createUseCase.execute(any()) } answers {
            val draft = firstArg<CreateOrderDraft>()
            OperatorCreateResult.AwaitingSync(
                orderUuid = draft.orderId,
                createOperationId = draft.operationId,
                previewTotalKopecks = 10000,
                syncStatus = LocalOrderSyncStatus.PENDING_SYNC,
            )
        }
        vm.createOrder()
        advanceUntilIdle()
        assertEquals(RecoveryUiKind.AwaitingSync, vm.state.value.createRecovery)
        assertFalse(vm.state.value.unknownCreateResult)

        session.resetForNewOrder()
        session.addProduct(product(10000))
        coEvery { createUseCase.execute(any()) } answers {
            val draft = firstArg<CreateOrderDraft>()
            OperatorCreateResult.UnknownResult(
                orderUuid = draft.orderId,
                createOperationId = draft.operationId,
                previewTotalKopecks = 10000,
                message = "timeout",
            )
        }
        vm.createOrder()
        advanceUntilIdle()
        assertEquals(RecoveryUiKind.UnknownOutcome, vm.state.value.createRecovery)
        assertTrue(vm.state.value.unknownCreateResult)
    }

    @Test
    fun `confirmPayment requires checkbox and separate action`() = runTest(dispatcher) {
        subscribeState()
        coEvery { createUseCase.execute(any()) } answers {
            val draft = firstArg<CreateOrderDraft>()
            OperatorCreateResult.Synced(order(draft.orderId, total = 10000))
        }
        coEvery { confirmUseCase.execute(any(), any()) } answers {
            val draft = firstArg<ConfirmPaymentDraft>()
            OperatorConfirmResult.Confirmed(order(draft.orderId, total = 10000, payment = "PAID"))
        }

        vm.createOrder()
        advanceUntilIdle()
        assertTrue(vm.state.value.canConfirmPayment)

        vm.confirmPayment()
        advanceUntilIdle()
        coVerify(exactly = 0) { confirmUseCase.execute(any(), any()) }
        assertEquals("Подтвердите, что заказ уже оплачен", vm.state.value.errorMessage)

        vm.onConfirmedChange(true)
        advanceUntilIdle()
        vm.confirmPayment()
        advanceUntilIdle()
        coVerify(exactly = 1) { confirmUseCase.execute(any(), any()) }
        assertNotNull(vm.state.value.completedOrder)
    }

    @Test
    fun `totals mismatch shows both amounts and does not auto confirm`() = runTest(dispatcher) {
        subscribeState()
        coEvery { createUseCase.execute(any()) } answers {
            val draft = firstArg<CreateOrderDraft>()
            OperatorCreateResult.Synced(order(draft.orderId, total = 15000))
        }
        vm.createOrder()
        advanceUntilIdle()
        val afterCreate = vm.state.value
        assertTrue(afterCreate.orderCreated)
        assertTrue(afterCreate.totalsMismatch)
        assertEquals(10000L, afterCreate.previewTotalKopecks)
        assertEquals(15000L, afterCreate.serverTotalKopecks)
        coVerify(exactly = 0) { confirmUseCase.execute(any(), any()) }
    }

    @Test
    fun `payment retry reuses frozen payload`() = runTest(dispatcher) {
        subscribeState()
        coEvery { createUseCase.execute(any()) } answers {
            val draft = firstArg<CreateOrderDraft>()
            OperatorCreateResult.Synced(order(draft.orderId, total = 10000))
        }
        val paymentBodies = mutableListOf<ConfirmPaymentDraft>()
        coEvery { confirmUseCase.execute(capture(paymentBodies), any()) } returnsMany listOf(
            OperatorConfirmResult.UnknownResult("ord", "pay", "down"),
            OperatorConfirmResult.Confirmed(order("ord", total = 10000, payment = "PAID")),
        )

        vm.createOrder()
        advanceUntilIdle()
        vm.onConfirmedChange(true)
        vm.onPaymentMethodChange("CASH_EXTERNAL")
        vm.onPaymentReferenceChange("ref-a")
        advanceUntilIdle()
        vm.confirmPayment()
        advanceUntilIdle()
        assertTrue(vm.state.value.unknownPaymentResult)

        vm.onPaymentMethodChange("CARD_EXTERNAL")
        vm.onPaymentReferenceChange("ref-b")
        advanceUntilIdle()
        assertEquals("CASH_EXTERNAL", vm.state.value.paymentMethod)
        assertEquals("ref-a", vm.state.value.paymentReference)
        vm.confirmPayment()
        advanceUntilIdle()

        assertEquals(2, paymentBodies.size)
        assertEquals(paymentBodies[0], paymentBodies[1])
    }

    @Test
    fun `create retry reuses identical draft`() = runTest(dispatcher) {
        subscribeState()
        val createBodies = mutableListOf<CreateOrderDraft>()
        coEvery { createUseCase.execute(capture(createBodies)) } returnsMany listOf(
            OperatorCreateResult.Failed(AppError.Network("down")),
            OperatorCreateResult.Synced(order("x", total = 10000)),
        )

        vm.createOrder()
        advanceUntilIdle()
        assertTrue(vm.state.value.unknownCreateResult)

        vm.createOrder()
        advanceUntilIdle()

        assertEquals(2, createBodies.size)
        assertEquals(createBodies[0], createBodies[1])
        assertEquals(createBodies[0].operationId, createBodies[1].operationId)
    }

    @Test
    fun `PRICE_CONFLICT keeps local order visible as conflict`() = runTest(dispatcher) {
        subscribeState()
        coEvery { createUseCase.execute(any()) } answers {
            val draft = firstArg<CreateOrderDraft>()
            OperatorCreateResult.Conflict(
                orderUuid = draft.orderId,
                createOperationId = draft.operationId,
                previewTotalKopecks = 10000,
                message = "PRICE_CONFLICT: snapshot mismatch",
            )
        }
        vm.createOrder()
        advanceUntilIdle()
        assertTrue(vm.state.value.createConflict)
        assertTrue(vm.state.value.orderCreated)
        assertTrue(session.isCartLocked())
        assertNotNull(session.pending.value)
        assertFalse(vm.state.value.canConfirmPayment)
    }

    @Test
    fun `MENU_VERSION_STALE conflict keeps operation`() = runTest(dispatcher) {
        subscribeState()
        coEvery { createUseCase.execute(any()) } answers {
            val draft = firstArg<CreateOrderDraft>()
            OperatorCreateResult.Conflict(
                orderUuid = draft.orderId,
                createOperationId = draft.operationId,
                previewTotalKopecks = 10000,
                message = "MENU_VERSION_STALE: stale",
            )
        }
        vm.createOrder()
        advanceUntilIdle()
        assertTrue(session.isCartLocked())
        assertTrue(vm.state.value.createConflict)
        assertFalse(vm.state.value.canCreateOrder)
    }

    @Test
    fun `VALIDATION_ERROR allows fixing and retrying with new ids`() = runTest(dispatcher) {
        subscribeState()
        val bodies = mutableListOf<CreateOrderDraft>()
        coEvery { createUseCase.execute(capture(bodies)) } returnsMany listOf(
            OperatorCreateResult.Failed(AppError.Validation("bad", code = "VALIDATION_ERROR")),
            OperatorCreateResult.Synced(order("ok", total = 10000)),
        )
        vm.createOrder()
        advanceUntilIdle()
        assertEquals(RecoveryUiKind.FinalFailure, vm.state.value.createRecovery)
        assertTrue(session.addProduct(product(price = 10000)))

        vm.createOrder()
        advanceUntilIdle()
        assertNotEquals(bodies[0].operationId, bodies[1].operationId)
    }

    @Test
    fun `awaiting sync shows local uuid without server number`() = runTest(dispatcher) {
        subscribeState()
        coEvery { createUseCase.execute(any()) } answers {
            val draft = firstArg<CreateOrderDraft>()
            OperatorCreateResult.AwaitingSync(
                orderUuid = draft.orderId,
                createOperationId = draft.operationId,
                previewTotalKopecks = 10000,
                syncStatus = LocalOrderSyncStatus.PENDING_SYNC,
            )
        }
        vm.createOrder()
        advanceUntilIdle()
        assertTrue(vm.state.value.awaitingSync)
        assertNull(vm.state.value.orderNumber)
        assertNotNull(vm.state.value.orderUuid)
        assertEquals(RecoveryUiKind.AwaitingSync, vm.state.value.createRecovery)
    }

    @Test
    fun `HTTP 500 on payment keeps frozen payment draft`() = runTest(dispatcher) {
        subscribeState()
        coEvery { createUseCase.execute(any()) } answers {
            OperatorCreateResult.Synced(order(firstArg<CreateOrderDraft>().orderId, total = 10000))
        }
        val payments = mutableListOf<ConfirmPaymentDraft>()
        coEvery { confirmUseCase.execute(capture(payments), any()) } returnsMany listOf(
            OperatorConfirmResult.UnknownResult("ord", "pay", "500"),
            OperatorConfirmResult.Confirmed(order("ord", total = 10000, payment = "PAID")),
        )
        vm.createOrder()
        advanceUntilIdle()
        vm.onConfirmedChange(true)
        advanceUntilIdle()
        vm.confirmPayment()
        advanceUntilIdle()
        assertEquals(RecoveryUiKind.UnknownOutcome, vm.state.value.paymentRecovery)
        assertFalse(session.canEditPaymentFields())

        vm.confirmPayment()
        advanceUntilIdle()
        assertEquals(payments[0], payments[1])
    }

    @Test
    fun `IDEMPOTENCY_CONFLICT does not reset create operation`() = runTest(dispatcher) {
        subscribeState()
        coEvery { createUseCase.execute(any()) } returns OperatorCreateResult.Failed(
            AppError.Conflict("IDEMPOTENCY_CONFLICT", "payload mismatch"),
        )
        vm.createOrder()
        advanceUntilIdle()
        val pending = session.pending.value
        assertNotNull(pending)
        assertEquals(RecoveryUiKind.IdempotencyConflict, vm.state.value.createRecovery)
        assertFalse(vm.state.value.canCreateOrder)
        assertTrue(pending!!.createIdempotencyConflict)
        assertTrue(session.isCartLocked())
    }

    @Test
    fun `payment final failure clears draft but keeps created order`() = runTest(dispatcher) {
        subscribeState()
        coEvery { createUseCase.execute(any()) } answers {
            OperatorCreateResult.Synced(order(firstArg<CreateOrderDraft>().orderId, total = 10000))
        }
        val payments = mutableListOf<ConfirmPaymentDraft>()
        coEvery { confirmUseCase.execute(capture(payments), any()) } returnsMany listOf(
            OperatorConfirmResult.Failed(
                AppError.Validation("payment_method is required", code = "VALIDATION_ERROR"),
            ),
            OperatorConfirmResult.Confirmed(order("ord", total = 10000, payment = "PAID")),
        )
        vm.createOrder()
        advanceUntilIdle()
        vm.onConfirmedChange(true)
        advanceUntilIdle()
        vm.confirmPayment()
        advanceUntilIdle()

        assertEquals(RecoveryUiKind.FinalFailure, vm.state.value.paymentRecovery)
        assertNotNull(session.pending.value?.createdOrder)
        assertNull(session.pending.value?.paymentOperationId)
        assertTrue(session.canEditPaymentFields())

        vm.onPaymentMethodChange("CARD_EXTERNAL")
        advanceUntilIdle()
        vm.confirmPayment()
        advanceUntilIdle()
        assertEquals(2, payments.size)
        assertNotEquals(payments[0].operationId, payments[1].operationId)
        assertEquals("CARD_EXTERNAL", payments[1].paymentMethod)
    }
}
