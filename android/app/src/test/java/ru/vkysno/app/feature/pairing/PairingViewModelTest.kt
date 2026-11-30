package ru.vkysno.app.feature.pairing

import io.mockk.coEvery
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import ru.vkysno.app.core.work.HeartbeatCoordinator
import ru.vkysno.app.domain.model.AppError
import ru.vkysno.app.domain.model.RegisteredDevice
import ru.vkysno.app.domain.repository.DeviceRepository
import ru.vkysno.app.domain.repository.Result

@OptIn(ExperimentalCoroutinesApi::class)
class PairingViewModelTest {

    private val dispatcher = StandardTestDispatcher()
    private lateinit var repository: DeviceRepository
    private lateinit var heartbeatCoordinator: HeartbeatCoordinator
    private lateinit var viewModel: PairingViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        repository = mockk()
        heartbeatCoordinator = mockk(relaxed = true)
        viewModel = PairingViewModel(repository, heartbeatCoordinator)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `successful pairing updates state and schedules heartbeat`() = runTest {
        val device = RegisteredDevice(
            id = "id-1",
            name = "Kitchen Hot 1",
            deviceType = "KITCHEN",
            role = "KITCHEN",
            kitchenStationCode = "HOT",
            isActive = true,
            registeredAt = null,
            appVersion = "1.0.0",
        )
        coEvery { repository.pairDevice(any(), any()) } returns Result.Success(device)

        viewModel.onCodeChange("AB12-CD34")
        viewModel.onNameChange("Kitchen Hot 1")
        viewModel.submit()
        advanceUntilIdle()

        val state = viewModel.state.value
        assertEquals(device, state.pairedDevice)
        assertNull(state.errorMessage)
        assertTrue(!state.isSubmitting)
        verify(exactly = 1) { heartbeatCoordinator.ensureScheduled() }
    }

    @Test
    fun `invalid code surfaces user-facing error and does not mark paired`() = runTest {
        coEvery { repository.pairDevice(any(), any()) } returns Result.Failure(AppError.PairingCodeInvalid)

        viewModel.onCodeChange("BAD")
        viewModel.onNameChange("Device")
        viewModel.submit()
        advanceUntilIdle()

        val state = viewModel.state.value
        assertNull(state.pairedDevice)
        assertEquals(AppError.PairingCodeInvalid.toUserMessage(), state.errorMessage)
        verify(exactly = 0) { heartbeatCoordinator.ensureScheduled() }
    }

    @Test
    fun `token persist failure is critical and not success`() = runTest {
        coEvery { repository.pairDevice(any(), any()) } returns Result.Failure(AppError.TokenPersistFailed)

        viewModel.onCodeChange("AB12-CD34")
        viewModel.onNameChange("Device")
        viewModel.submit()
        advanceUntilIdle()

        val state = viewModel.state.value
        assertNull(state.pairedDevice)
        assertTrue(state.errorMessage!!.contains("новый код"))
    }

    @Test
    fun `blank fields are rejected locally`() = runTest {
        viewModel.submit()
        advanceUntilIdle()
        assertEquals("Введите код pairing", viewModel.state.value.errorMessage)
    }
}
