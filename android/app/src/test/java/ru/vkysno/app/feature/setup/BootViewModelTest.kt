package ru.vkysno.app.feature.setup

import app.cash.turbine.test
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import ru.vkysno.app.core.work.SyncCoordinator
import ru.vkysno.app.domain.repository.DeviceRepository

@OptIn(ExperimentalCoroutinesApi::class)
class BootViewModelTest {

    private val dispatcher = StandardTestDispatcher()
    private lateinit var repository: DeviceRepository
    private lateinit var syncCoordinator: SyncCoordinator
    private val serverUrl = MutableStateFlow<String?>("http://192.168.1.10:8000")
    private val isPaired = MutableStateFlow(false)

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        repository = mockk(relaxed = true)
        syncCoordinator = mockk(relaxed = true)
        every { repository.serverBaseUrl } returns serverUrl
        every { repository.isPaired } returns isPaired
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `incomplete registration is reconciled before route selection`() = runTest {
        isPaired.value = false
        serverUrl.value = "http://192.168.1.10:8000"
        coEvery { repository.reconcileLocalRegistration() } coAnswers {
            // Simulate cleanup turning incomplete state into unpaired.
            isPaired.value = false
        }

        val viewModel = BootViewModel(repository, syncCoordinator)
        viewModel.state.test {
            assertEquals(BootDestination.Loading, awaitItem().destination)
            advanceUntilIdle()
            assertEquals(BootDestination.Pairing, awaitItem().destination)
            cancelAndIgnoreRemainingEvents()
        }
        coVerify(exactly = 1) { repository.reconcileLocalRegistration() }
        io.mockk.verify(exactly = 1) { syncCoordinator.ensurePendingSyncOnAppStart() }
    }

    @Test
    fun `full registration opens DeviceStatus only after reconcile`() = runTest {
        isPaired.value = true
        serverUrl.value = "http://192.168.1.10:8000"
        coEvery { repository.reconcileLocalRegistration() } returns Unit

        val viewModel = BootViewModel(repository, syncCoordinator)
        viewModel.state.test {
            assertEquals(BootDestination.Loading, awaitItem().destination)
            advanceUntilIdle()
            assertEquals(BootDestination.DeviceStatus, awaitItem().destination)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `reconcile failure does not open DeviceStatus`() = runTest {
        isPaired.value = true
        serverUrl.value = "http://192.168.1.10:8000"
        coEvery { repository.reconcileLocalRegistration() } throws IllegalStateException("cleanup failed")

        val viewModel = BootViewModel(repository, syncCoordinator)
        viewModel.state.test {
            assertEquals(BootDestination.Loading, awaitItem().destination)
            advanceUntilIdle()
            val error = awaitItem()
            assertEquals(BootDestination.Error, error.destination)
            assertTrue(error.errorMessage!!.contains("cleanup failed"))
            assertNotEquals(BootDestination.DeviceStatus, error.destination)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `loading is emitted while reconcile is in flight`() = runTest {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        coEvery { repository.reconcileLocalRegistration() } coAnswers {
            gate.await()
        }
        isPaired.value = true

        val viewModel = BootViewModel(repository, syncCoordinator)
        viewModel.state.test {
            assertEquals(BootDestination.Loading, awaitItem().destination)
            // Still loading — reconcile not finished, even though isPaired=true.
            expectNoEvents()
            gate.complete(Unit)
            advanceUntilIdle()
            assertEquals(BootDestination.DeviceStatus, awaitItem().destination)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `cancellation during reconcile is not turned into Error`() = runTest {
        isPaired.value = true
        coEvery { repository.reconcileLocalRegistration() } throws CancellationException("cancelled")

        val viewModel = BootViewModel(repository, syncCoordinator)
        viewModel.state.test {
            assertEquals(BootDestination.Loading, awaitItem().destination)
            advanceUntilIdle()
            expectNoEvents()
            assertEquals(BootDestination.Loading, viewModel.state.value.destination)
            assertNotEquals(BootDestination.Error, viewModel.state.value.destination)
            cancelAndIgnoreRemainingEvents()
        }
    }
}
