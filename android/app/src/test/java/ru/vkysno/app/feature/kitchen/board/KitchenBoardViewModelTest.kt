package ru.vkysno.app.feature.kitchen.board

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import ru.vkysno.app.core.database.KitchenItemDao
import ru.vkysno.app.core.database.KitchenItemEntity
import ru.vkysno.app.data.remote.kitchen.KitchenRealtimeEvent
import ru.vkysno.app.data.remote.kitchen.KitchenWebSocketClient
import ru.vkysno.app.data.remote.kitchen.KitchenWsState
import ru.vkysno.app.domain.kitchen.KitchenUpdateItemStatusUseCase
import ru.vkysno.app.domain.kitchen.KitchenUpdateResult
import ru.vkysno.app.domain.model.KitchenBoard
import ru.vkysno.app.domain.model.KitchenItem
import ru.vkysno.app.domain.model.KitchenItemStatus
import ru.vkysno.app.domain.model.RegisteredDevice
import ru.vkysno.app.domain.repository.DeviceRepository
import ru.vkysno.app.domain.repository.KitchenRepository
import ru.vkysno.app.domain.repository.Result
import ru.vkysno.app.feature.kitchen.KitchenOutboxState
import ru.vkysno.app.feature.kitchen.KitchenSyncUiKind

@OptIn(ExperimentalCoroutinesApi::class)
class KitchenBoardViewModelTest {

    private val dispatcher = StandardTestDispatcher()
    private lateinit var kitchenRepository: KitchenRepository
    private lateinit var updateUseCase: KitchenUpdateItemStatusUseCase
    private lateinit var kitchenItemDao: KitchenItemDao
    private lateinit var outboxState: KitchenOutboxState
    private lateinit var deviceRepository: DeviceRepository
    private lateinit var webSocketClient: KitchenWebSocketClient
    private lateinit var wsEvents: MutableSharedFlow<KitchenRealtimeEvent>
    private lateinit var wsState: MutableStateFlow<KitchenWsState>

    private fun item(
        id: String = "item-1",
        status: KitchenItemStatus = KitchenItemStatus.NEW,
    ) = KitchenItem(
        id = id,
        orderItemId = "oi-1",
        orderId = "ord",
        orderNumber = 7,
        productName = "Борщ",
        quantity = 1,
        comment = "",
        status = status,
        stationCode = "HOT",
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
        updateUseCase = mockk()
        kitchenItemDao = mockk(relaxed = true)
        outboxState = mockk(relaxed = true)
        deviceRepository = mockk()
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
        coEvery { kitchenItemDao.getById(any()) } returns KitchenItemEntity(
            taskId = "item-1",
            orderItemId = "oi-1",
            orderId = "ord",
            orderNumber = 7,
            productName = "Борщ",
            quantity = 1,
            comment = "",
            stationCode = "HOT",
            serverStatus = "NEW",
            localDesiredStatus = null,
            createdAt = "2026-11-30T12:00:00Z",
            updatedAtEpochMs = 1L,
            cachedAtEpochMs = 1L,
        )
        coEvery { outboxState.pendingForItem(any()) } returns null
        coEvery { outboxState.syncLabel(any()) } returns KitchenSyncUiKind.Synced
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun createVm(): KitchenBoardViewModel =
        KitchenBoardViewModel(
            kitchenRepository,
            updateUseCase,
            kitchenItemDao,
            outboxState,
            deviceRepository,
            webSocketClient,
        )

    private fun kotlinx.coroutines.test.TestScope.subscribe(vm: KitchenBoardViewModel) {
        backgroundScope.launch { vm.state.collect { } }
        advanceUntilIdle()
    }

    @Test
    fun `changeStatus goes through outbox use case not repository updateStatus`() = runTest(dispatcher) {
        coEvery { updateUseCase.execute("item-1", KitchenItemStatus.PREPARING) } returns
            KitchenUpdateResult.Confirmed(item(status = KitchenItemStatus.PREPARING))
        val vm = createVm()
        subscribe(vm)
        vm.changeStatus("item-1", KitchenItemStatus.PREPARING)
        advanceUntilIdle()
        coVerify(exactly = 1) { updateUseCase.execute("item-1", KitchenItemStatus.PREPARING) }
        coVerify(exactly = 0) { kitchenRepository.updateStatus(any()) }
        assertEquals(KitchenItemStatus.PREPARING, vm.state.value.preparingItems.first().item.status)
    }

    @Test
    fun `awaiting sync shows local save message without treating as server confirm`() = runTest(dispatcher) {
        coEvery { updateUseCase.execute(any(), any()) } returns KitchenUpdateResult.AwaitingSync(
            item = item(),
            operationId = "op-1",
            targetStatus = KitchenItemStatus.PREPARING,
        )
        coEvery { outboxState.syncLabel(any()) } returns KitchenSyncUiKind.AwaitingSend
        coEvery { kitchenItemDao.getById(any()) } returns KitchenItemEntity(
            taskId = "item-1",
            orderItemId = "oi-1",
            orderId = "ord",
            orderNumber = 7,
            productName = "Борщ",
            quantity = 1,
            comment = "",
            stationCode = "HOT",
            serverStatus = "NEW",
            localDesiredStatus = "PREPARING",
            createdAt = "2026-11-30T12:00:00Z",
            updatedAtEpochMs = 1L,
            cachedAtEpochMs = 1L,
        )
        val vm = createVm()
        subscribe(vm)
        vm.changeStatus("item-1", KitchenItemStatus.PREPARING)
        advanceUntilIdle()
        assertTrue(vm.state.value.actionMessage!!.contains("локально", ignoreCase = true))
        // Still in NEW column by server status.
        assertTrue(vm.state.value.newItems.any { it.item.id == "item-1" })
        assertTrue(vm.state.value.preparingItems.isEmpty())
    }

    @Test
    fun `ws refresh does not call updateStatus`() = runTest(dispatcher) {
        val vm = createVm()
        subscribe(vm)
        wsEvents.emit(KitchenRealtimeEvent.ItemStatusChanged("item-1", "PREPARING"))
        advanceUntilIdle()
        coVerify(atLeast = 2) { kitchenRepository.loadBoard() }
        coVerify(exactly = 0) { kitchenRepository.updateStatus(any()) }
        coVerify(exactly = 0) { updateUseCase.execute(any(), any()) }
    }

    @Test
    fun `columns use server status not desired`() = runTest(dispatcher) {
        val vm = createVm()
        subscribe(vm)
        assertFalse(vm.state.value.newItems.isEmpty())
        assertTrue(vm.state.value.preparingItems.isEmpty())
    }
}
