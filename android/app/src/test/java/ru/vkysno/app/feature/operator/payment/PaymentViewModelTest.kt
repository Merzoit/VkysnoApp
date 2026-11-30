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
}
