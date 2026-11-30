package ru.vkysno.app.feature.kitchen.board

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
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
import ru.vkysno.app.data.remote.kitchen.KitchenRealtimeEvent
import ru.vkysno.app.data.remote.kitchen.KitchenWebSocketClient
import ru.vkysno.app.data.remote.kitchen.KitchenWsState
import ru.vkysno.app.domain.model.AppError
import ru.vkysno.app.domain.model.KitchenBoard
import ru.vkysno.app.domain.model.KitchenItem
import ru.vkysno.app.domain.model.KitchenItemStatus
import ru.vkysno.app.domain.model.KitchenStatusUpdateDraft
import ru.vkysno.app.domain.model.RegisteredDevice
import ru.vkysno.app.domain.repository.DeviceRepository
import ru.vkysno.app.domain.repository.KitchenRepository
import ru.vkysno.app.domain.repository.Result
import ru.vkysno.app.feature.kitchen.KitchenPendingOps

@OptIn(ExperimentalCoroutinesApi::class)
class KitchenBoardViewModelTest {

    private val dispatcher = StandardTestDispatcher()
    private lateinit var kitchenRepository: KitchenRepository
    private lateinit var deviceRepository: DeviceRepository
    private lateinit var pendingOps: KitchenPendingOps
    private lateinit var webSocketClient: KitchenWebSocketClient
    private lateinit var wsEvents: MutableSharedFlow<KitchenRealtimeEvent>
    private lateinit var wsState: MutableStateFlow<KitchenWsState>

    private fun item(
        id: String = "item-1",
        status: KitchenItemStatus = KitchenItemStatus.NEW,
    ) = KitchenItem(
        id = id,
        orderId = "ord",
        orderNumber = 7,
        productName = "Борщ",
        quantity = 1,
        comment = "",
        status = status,
        createdAt = "2026-11-30T12:00:00Z",
    )

    private fun kitchenDevice() = RegisteredDevice(
        id = "d1",
        name = "Pad",
        deviceType = "KITCHEN",
        role = "KITCHEN",
        kitchenStationCode = "HOT",
        isActive = true,
        registeredAt = null,
        appVersion = null,
    )

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        kitchenRepository = mockk()
        deviceRepository = mockk()
        pendingOps = KitchenPendingOps()
        webSocketClient = mockk(relaxed = true)
        wsEvents = MutableSharedFlow(extraBufferCapacity = 16)
        wsState = MutableStateFlow(KitchenWsState.Disconnected)
        every { deviceRepository.registeredDevice } returns flowOf(kitchenDevice())
        every { webSocketClient.state } returns wsState
        every { webSocketClient.events } returns wsEvents
        every { webSocketClient.start() } returns Unit
        every { webSocketClient.stop() } returns Unit
        coEvery { kitchenRepository.loadBoard() } returns Result.Success(
            KitchenBoard("HOT", listOf(item())),
        )
        coEvery { kitchenRepository.getItem(any()) } answers {
            Result.Success(item(id = firstArg(), status = KitchenItemStatus.NEW))
        }
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun createVm(): KitchenBoardViewModel =
        KitchenBoardViewModel(kitchenRepository, deviceRepository, pendingOps, webSocketClient)

    private fun kotlinx.coroutines.test.TestScope.subscribe(vm: KitchenBoardViewModel) {
        backgroundScope.launch { vm.state.collect { } }
        advanceUntilIdle()
    }

    @Test
    fun `unknown result retry sends same operation id and payload`() = runTest(dispatcher) {
        val drafts = mutableListOf<KitchenStatusUpdateDraft>()
        coEvery { kitchenRepository.updateStatus(capture(drafts)) } returnsMany listOf(
            Result.Failure(AppError.Network("down")),
            Result.Success(item(status = KitchenItemStatus.PREPARING)),
        )
        val vm = createVm()
        subscribe(vm)

        vm.changeStatus("item-1", KitchenItemStatus.PREPARING)
        advanceUntilIdle()
        assertTrue(pendingOps.get("item-1")!!.unknownResult)
        // Server still NEW — no optimistic update.
        assertEquals(KitchenItemStatus.NEW, vm.state.value.newItems.single().item.status)

        vm.changeStatus("item-1", KitchenItemStatus.PREPARING)
        advanceUntilIdle()
        assertEquals(2, drafts.size)
        assertEquals(drafts[0], drafts[1])
        assertNull(pendingOps.get("item-1"))
        assertEquals(KitchenItemStatus.PREPARING, vm.state.value.preparingItems.single().item.status)
    }

    @Test
    fun `unknown result different target does not mint new uuid`() = runTest(dispatcher) {
        coEvery { kitchenRepository.updateStatus(any()) } returns Result.Failure(AppError.Timeout)
        val vm = createVm()
        subscribe(vm)
        vm.changeStatus("item-1", KitchenItemStatus.PREPARING)
        advanceUntilIdle()
        val opId = pendingOps.get("item-1")!!.operationId

        vm.changeStatus("item-1", KitchenItemStatus.CANCELLED)
        advanceUntilIdle()
        coVerify(exactly = 1) { kitchenRepository.updateStatus(any()) }
        assertEquals(opId, pendingOps.get("item-1")!!.operationId)
        assertEquals(KitchenItemStatus.PREPARING, pendingOps.get("item-1")!!.targetStatus)
        assertTrue(vm.state.value.actionMessage!!.contains("предыдущую операцию", ignoreCase = true))
    }

    @Test
    fun `snapshot confirms target and clears pending`() = runTest(dispatcher) {
        coEvery { kitchenRepository.updateStatus(any()) } returns Result.Failure(AppError.Server(500, "x"))
        val vm = createVm()
        subscribe(vm)
        vm.changeStatus("item-1", KitchenItemStatus.PREPARING)
        advanceUntilIdle()
        assertTrue(pendingOps.get("item-1")!!.unknownResult)

        coEvery { kitchenRepository.loadBoard() } returns Result.Success(
            KitchenBoard("HOT", listOf(item(status = KitchenItemStatus.PREPARING))),
        )
        vm.refresh()
        advanceUntilIdle()
        assertNull(pendingOps.get("item-1"))
        assertEquals(1, vm.state.value.preparingItems.size)
    }

    @Test
    fun `snapshot does not confirm target keeps pending`() = runTest(dispatcher) {
        coEvery { kitchenRepository.updateStatus(any()) } returns Result.Failure(AppError.Network("n"))
        val vm = createVm()
        subscribe(vm)
        vm.changeStatus("item-1", KitchenItemStatus.PREPARING)
        advanceUntilIdle()
        val opId = pendingOps.get("item-1")!!.operationId

        coEvery { kitchenRepository.loadBoard() } returns Result.Success(
            KitchenBoard("HOT", listOf(item(status = KitchenItemStatus.NEW))),
        )
        vm.refresh()
        advanceUntilIdle()
        assertEquals(opId, pendingOps.get("item-1")!!.operationId)
    }

    @Test
    fun `idempotency conflict blocks new operations`() = runTest(dispatcher) {
        coEvery { kitchenRepository.updateStatus(any()) } returns Result.Failure(
            AppError.Conflict("IDEMPOTENCY_CONFLICT", "conflict"),
        )
        coEvery { kitchenRepository.getItem("item-1") } returns Result.Success(item())
        val vm = createVm()
        subscribe(vm)
        vm.changeStatus("item-1", KitchenItemStatus.PREPARING)
        advanceUntilIdle()
        assertTrue(pendingOps.get("item-1")!!.idempotencyConflict)

        vm.changeStatus("item-1", KitchenItemStatus.CANCELLED)
        advanceUntilIdle()
        coVerify(exactly = 1) { kitchenRepository.updateStatus(any()) }
        assertTrue(vm.state.value.newItems.single().idempotencyConflict)
        assertTrue(vm.state.value.newItems.single().actions.isEmpty())
    }

    @Test
    fun `ORDER_STATE_ERROR refreshes item and clears pending`() = runTest(dispatcher) {
        coEvery { kitchenRepository.loadBoard() } returns Result.Success(
            KitchenBoard("HOT", listOf(item(status = KitchenItemStatus.PREPARING))),
        )
        coEvery { kitchenRepository.updateStatus(any()) } returns Result.Failure(
            AppError.Conflict("ORDER_STATE_ERROR", "bad"),
        )
        coEvery { kitchenRepository.getItem("item-1") } returns Result.Success(
            item(status = KitchenItemStatus.PREPARING),
        )
        val vm = createVm()
        subscribe(vm)
        vm.changeStatus("item-1", KitchenItemStatus.READY)
        advanceUntilIdle()
        assertNull(pendingOps.get("item-1"))
        coVerify(exactly = 1) { kitchenRepository.getItem("item-1") }
        assertEquals(KitchenItemStatus.PREPARING, vm.state.value.preparingItems.single().item.status)
    }

    @Test
    fun `server failure does not optimistic update`() = runTest(dispatcher) {
        coEvery { kitchenRepository.updateStatus(any()) } returns Result.Failure(AppError.Server(503, "x"))
        val vm = createVm()
        subscribe(vm)
        vm.changeStatus("item-1", KitchenItemStatus.PREPARING)
        advanceUntilIdle()
        assertEquals(KitchenItemStatus.NEW, vm.state.value.newItems.single().item.status)
        assertTrue(pendingOps.get("item-1")!!.unknownResult)
    }

    @Test
    fun `websocket event triggers REST refresh without duplicates`() = runTest(dispatcher) {
        val vm = createVm()
        subscribe(vm)
        coVerify(exactly = 1) { kitchenRepository.loadBoard() }

        coEvery { kitchenRepository.loadBoard() } returns Result.Success(
            KitchenBoard("HOT", listOf(item("item-1"), item("item-2"))),
        )
        wsEvents.emit(KitchenRealtimeEvent.ItemsCreated("ord", listOf("item-2")))
        advanceUntilIdle()
        wsEvents.emit(KitchenRealtimeEvent.ItemStatusChanged("item-2", "PREPARING"))
        advanceUntilIdle()
        coVerify(atLeast = 3) { kitchenRepository.loadBoard() }
        val ids = (
            vm.state.value.newItems +
                vm.state.value.preparingItems +
                vm.state.value.readyItems
            ).map { it.item.id }
        assertEquals(ids.distinct(), ids)
        assertEquals(2, ids.size)
    }

    @Test
    fun `WS unavailable REST refresh and status update still work`() = runTest(dispatcher) {
        wsState.value = KitchenWsState.Failed
        coEvery { kitchenRepository.updateStatus(any()) } returns Result.Success(
            item(status = KitchenItemStatus.PREPARING),
        )
        val vm = createVm()
        subscribe(vm)
        assertEquals(KitchenWsState.Failed, vm.state.value.wsState)

        vm.refresh()
        advanceUntilIdle()
        assertTrue(vm.state.value.restOnline)

        vm.changeStatus("item-1", KitchenItemStatus.PREPARING)
        advanceUntilIdle()
        assertEquals(1, vm.state.value.preparingItems.size)
        coVerify(atLeast = 1) { kitchenRepository.updateStatus(any()) }
    }

    @Test
    fun `view model starts websocket and REST works when WS failed`() = runTest(dispatcher) {
        wsState.value = KitchenWsState.Failed
        val vm = createVm()
        subscribe(vm)
        verify(exactly = 1) { webSocketClient.start() }
        assertEquals(KitchenWsState.Failed, vm.state.value.wsState)
        assertTrue(vm.state.value.restOnline)
        assertEquals(1, vm.state.value.newItems.size)
    }

    @Test
    fun `unknown result UI exposes only pending target action`() = runTest(dispatcher) {
        coEvery { kitchenRepository.updateStatus(any()) } returns Result.Failure(AppError.Network("n"))
        val vm = createVm()
        subscribe(vm)
        vm.changeStatus("item-1", KitchenItemStatus.PREPARING)
        advanceUntilIdle()
        val ui = vm.state.value.newItems.single()
        assertTrue(ui.unknownResult)
        assertEquals(listOf(KitchenItemStatus.PREPARING), ui.actions)
        assertFalse(ui.actions.contains(KitchenItemStatus.CANCELLED))
    }

    @Test
    fun `in-flight pending survives target snapshot until unknown then reconciles`() = runTest(dispatcher) {
        val updateResult = CompletableDeferred<Result<KitchenItem>>()
        coEvery { kitchenRepository.updateStatus(any()) } coAnswers { updateResult.await() }

        val vm = createVm()
        subscribe(vm)

        vm.changeStatus("item-1", KitchenItemStatus.PREPARING)
        advanceUntilIdle()

        val pendingDuringFlight = pendingOps.get("item-1")
        assertNotNull(pendingDuringFlight)
        assertFalse(pendingDuringFlight!!.unknownResult)
        val opId = pendingDuringFlight.operationId

        coEvery { kitchenRepository.loadBoard() } returns Result.Success(
            KitchenBoard("HOT", listOf(item(status = KitchenItemStatus.PREPARING))),
        )
        vm.refresh()
        advanceUntilIdle()

        // Snapshot already shows PREPARING, but REST update is still in-flight — keep pending.
        assertEquals(opId, pendingOps.get("item-1")!!.operationId)
        assertFalse(pendingOps.get("item-1")!!.unknownResult)

        coEvery { kitchenRepository.getItem("item-1") } returns Result.Success(
            item(status = KitchenItemStatus.PREPARING),
        )
        updateResult.complete(Result.Failure(AppError.Network("down")))
        advanceUntilIdle()

        // After unknown classification, reconciliation against confirmed target clears pending.
        assertNull(pendingOps.get("item-1"))
        assertEquals(KitchenItemStatus.PREPARING, vm.state.value.preparingItems.single().item.status)
    }
}
