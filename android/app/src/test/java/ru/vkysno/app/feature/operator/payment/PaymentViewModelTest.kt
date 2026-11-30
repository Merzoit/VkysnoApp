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
import ru.vkysno.app.domain.model.AppError
import ru.vkysno.app.domain.model.ConfirmPaymentDraft
import ru.vkysno.app.domain.model.CreateOrderDraft
import ru.vkysno.app.domain.model.MenuProduct
import ru.vkysno.app.domain.model.OrderSummary
import ru.vkysno.app.domain.repository.OrderRepository
import ru.vkysno.app.domain.repository.Result
import ru.vkysno.app.feature.operator.OperatorSession

@OptIn(ExperimentalCoroutinesApi::class)
class PaymentViewModelTest {

    private val dispatcher = StandardTestDispatcher()
    private lateinit var orders: OrderRepository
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
        orders = mockk()
        session = OperatorSession()
        session.addProduct(product(10000))
        vm = PaymentViewModel(orders, session)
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
        coEvery { orders.createOrder(any()) } answers {
            val draft = firstArg<CreateOrderDraft>()
            Result.Success(order(draft.orderId, total = 10000))
        }
        vm.createOrder()
        advanceUntilIdle()
        coVerify(exactly = 1) { orders.createOrder(any()) }
        coVerify(exactly = 0) { orders.confirmPayment(any()) }
        assertTrue(vm.state.value.orderCreated)
        assertNull(vm.state.value.completedOrder)
    }

    @Test
    fun `confirmPayment unavailable until create succeeds`() = runTest(dispatcher) {
        subscribeState()
        assertFalse(vm.state.value.canConfirmPayment)
        vm.confirmPayment()
        advanceUntilIdle()
        coVerify(exactly = 0) { orders.confirmPayment(any()) }
        assertEquals("Сначала создайте заказ", vm.state.value.errorMessage)
    }

    @Test
    fun `confirmPayment requires checkbox and separate action`() = runTest(dispatcher) {
        subscribeState()
        coEvery { orders.createOrder(any()) } answers {
            val draft = firstArg<CreateOrderDraft>()
            Result.Success(order(draft.orderId, total = 10000))
        }
        coEvery { orders.confirmPayment(any()) } answers {
            val draft = firstArg<ConfirmPaymentDraft>()
            Result.Success(order(draft.orderId, total = 10000, payment = "PAID"))
        }

        vm.createOrder()
        advanceUntilIdle()
        assertTrue(vm.state.value.canConfirmPayment)

        vm.confirmPayment()
        advanceUntilIdle()
        coVerify(exactly = 0) { orders.confirmPayment(any()) }
        assertEquals("Подтвердите, что заказ уже оплачен", vm.state.value.errorMessage)

        vm.onConfirmedChange(true)
        advanceUntilIdle()
        assertTrue(vm.state.value.paymentConfirmedCheckbox)
        vm.confirmPayment()
        advanceUntilIdle()
        coVerify(exactly = 1) { orders.confirmPayment(any()) }
        assertNotNull(vm.state.value.completedOrder)
    }

    @Test
    fun `totals mismatch shows both amounts and does not auto confirm`() = runTest(dispatcher) {
        subscribeState()
        coEvery { orders.createOrder(any()) } answers {
            val draft = firstArg<CreateOrderDraft>()
            Result.Success(order(draft.orderId, total = 15000))
        }
        vm.createOrder()
        advanceUntilIdle()
        val afterCreate = vm.state.value
        assertTrue(afterCreate.orderCreated)
        assertTrue(afterCreate.totalsMismatch)
        assertEquals(10000L, afterCreate.previewTotalKopecks)
        assertEquals(15000L, afterCreate.serverTotalKopecks)
        coVerify(exactly = 0) { orders.confirmPayment(any()) }
    }

    @Test
    fun `payment retry reuses frozen payload`() = runTest(dispatcher) {
        subscribeState()
        coEvery { orders.createOrder(any()) } answers {
            val draft = firstArg<CreateOrderDraft>()
            Result.Success(order(draft.orderId, total = 10000))
        }
        val paymentBodies = mutableListOf<ConfirmPaymentDraft>()
        coEvery { orders.confirmPayment(capture(paymentBodies)) } returnsMany listOf(
            Result.Failure(AppError.Network("down")),
            Result.Success(order("ord", total = 10000, payment = "PAID")),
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
        // Fields stay frozen from the first payment attempt.
        assertEquals("CASH_EXTERNAL", vm.state.value.paymentMethod)
        assertEquals("ref-a", vm.state.value.paymentReference)
        vm.confirmPayment()
        advanceUntilIdle()

        assertEquals(2, paymentBodies.size)
        assertEquals(paymentBodies[0], paymentBodies[1])
        assertEquals("CASH_EXTERNAL", paymentBodies[0].paymentMethod)
        assertEquals("ref-a", paymentBodies[0].paymentReference)
        assertEquals(paymentBodies[0].operationId, paymentBodies[1].operationId)
        assertEquals(paymentBodies[0].paidAt, paymentBodies[1].paidAt)
    }

    @Test
    fun `create retry reuses identical draft`() = runTest(dispatcher) {
        subscribeState()
        val createBodies = mutableListOf<CreateOrderDraft>()
        coEvery { orders.createOrder(capture(createBodies)) } returnsMany listOf(
            Result.Failure(AppError.Network("down")),
            Result.Success(order("x", total = 10000)),
        )

        vm.createOrder()
        advanceUntilIdle()
        assertTrue(vm.state.value.unknownCreateResult)

        vm.createOrder()
        advanceUntilIdle()

        assertEquals(2, createBodies.size)
        assertEquals(createBodies[0], createBodies[1])
        assertEquals(createBodies[0].clientCreatedAt, createBodies[1].clientCreatedAt)
        assertEquals(createBodies[0].operationId, createBodies[1].operationId)
    }

    @Test
    fun `PRICE_CONFLICT unlocks cart and keeps items`() = runTest(dispatcher) {
        subscribeState()
        coEvery { orders.createOrder(any()) } returns Result.Failure(
            AppError.Conflict("PRICE_CONFLICT", "snapshot mismatch"),
        )
        vm.createOrder()
        advanceUntilIdle()
        assertEquals(RecoveryUiKind.FinalFailure, vm.state.value.createRecovery)
        assertFalse(session.isCartLocked())
        assertNull(session.pending.value)
        assertEquals(1, session.cart.value.lines.size)
        assertTrue(vm.state.value.errorMessage!!.contains("не создан", ignoreCase = true))
    }

    @Test
    fun `MENU_VERSION_STALE allows a new create operation`() = runTest(dispatcher) {
        subscribeState()
        val bodies = mutableListOf<CreateOrderDraft>()
        coEvery { orders.createOrder(capture(bodies)) } returnsMany listOf(
            Result.Failure(AppError.Conflict("MENU_VERSION_STALE", "stale")),
            Result.Success(order("new", total = 10000)),
        )
        vm.createOrder()
        advanceUntilIdle()
        assertNull(session.pending.value)
        assertFalse(session.isCartLocked())

        vm.createOrder()
        advanceUntilIdle()
        assertEquals(2, bodies.size)
        assertNotEquals(bodies[0].operationId, bodies[1].operationId)
        assertNotEquals(bodies[0].orderId, bodies[1].orderId)
        assertTrue(vm.state.value.orderCreated)
    }

    @Test
    fun `VALIDATION_ERROR allows fixing and retrying with new ids`() = runTest(dispatcher) {
        subscribeState()
        val bodies = mutableListOf<CreateOrderDraft>()
        coEvery { orders.createOrder(capture(bodies)) } returnsMany listOf(
            Result.Failure(AppError.Validation("bad", code = "VALIDATION_ERROR")),
            Result.Success(order("ok", total = 10000)),
        )
        vm.createOrder()
        advanceUntilIdle()
        assertEquals(RecoveryUiKind.FinalFailure, vm.state.value.createRecovery)
        assertTrue(session.addProduct(product(price = 10000))) // unlocked

        vm.createOrder()
        advanceUntilIdle()
        assertNotEquals(bodies[0].operationId, bodies[1].operationId)
    }

    @Test
    fun `HTTP 500 keeps frozen create draft`() = runTest(dispatcher) {
        subscribeState()
        val bodies = mutableListOf<CreateOrderDraft>()
        coEvery { orders.createOrder(capture(bodies)) } returnsMany listOf(
            Result.Failure(AppError.Server(500, "internal")),
            Result.Success(order("ok", total = 10000)),
        )
        vm.createOrder()
        advanceUntilIdle()
        assertEquals(RecoveryUiKind.UnknownOutcome, vm.state.value.createRecovery)
        assertTrue(session.isCartLocked())
        assertFalse(session.addProduct(product(price = 1)))

        vm.createOrder()
        advanceUntilIdle()
        assertEquals(bodies[0], bodies[1])
    }

    @Test
    fun `HTTP 500 on payment keeps frozen payment draft`() = runTest(dispatcher) {
        subscribeState()
        coEvery { orders.createOrder(any()) } answers {
            Result.Success(order(firstArg<CreateOrderDraft>().orderId, total = 10000))
        }
        val payments = mutableListOf<ConfirmPaymentDraft>()
        coEvery { orders.confirmPayment(capture(payments)) } returnsMany listOf(
            Result.Failure(AppError.Server(500, "internal")),
            Result.Success(order("ord", total = 10000, payment = "PAID")),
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
        coEvery { orders.createOrder(any()) } returns Result.Failure(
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
        assertTrue(vm.state.value.errorMessage!!.contains("идемпотентност", ignoreCase = true))
    }

    @Test
    fun `payment final failure clears draft but keeps created order`() = runTest(dispatcher) {
        subscribeState()
        coEvery { orders.createOrder(any()) } answers {
            Result.Success(order(firstArg<CreateOrderDraft>().orderId, total = 10000))
        }
        val payments = mutableListOf<ConfirmPaymentDraft>()
        coEvery { orders.confirmPayment(capture(payments)) } returnsMany listOf(
            Result.Failure(AppError.Validation("payment_method is required", code = "VALIDATION_ERROR")),
            Result.Success(order("ord", total = 10000, payment = "PAID")),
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
        assertNotEquals(payments[0].paidAt, payments[1].paidAt)
        assertEquals("CARD_EXTERNAL", payments[1].paymentMethod)
    }
}
