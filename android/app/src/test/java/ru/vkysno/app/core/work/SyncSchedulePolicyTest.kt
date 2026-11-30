package ru.vkysno.app.core.work

import androidx.work.ExistingWorkPolicy
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import ru.vkysno.app.core.database.OutboxDao
import ru.vkysno.app.core.database.OutboxOperationEntity
import ru.vkysno.app.core.sync.SyncEngine
import ru.vkysno.app.core.sync.SyncResult

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SyncSchedulePolicyTest {

    private lateinit var appContext: android.content.Context

    @Before
    fun setUp() {
        appContext = RuntimeEnvironment.getApplication()
        val config = androidx.work.Configuration.Builder()
            .setMinimumLoggingLevel(android.util.Log.DEBUG)
            .build()
        WorkManagerTestInitHelper.initializeTestWorkManager(appContext, config)
    }

    @Test
    fun networkConstraint_isConnected_notUnmetered() {
        val constraints = SyncSchedulePolicy.networkConstraints()
        assertEquals(NetworkType.CONNECTED, constraints.requiredNetworkType)
        assertFalse(constraints.requiresDeviceIdle())
    }

    @Test
    fun uniqueWork_keepPolicy_doesNotDuplicateImmediate() {
        val wm = WorkManager.getInstance(appContext)
        SyncScheduler.requestSync(appContext, wm)
        SyncScheduler.requestSync(appContext, wm)
        SyncScheduler.requestSync(appContext, wm)

        val infos = wm.getWorkInfosForUniqueWork(SyncSchedulePolicy.UNIQUE_IMMEDIATE).get()
        assertEquals(1, infos.size)
        assertEquals(ExistingWorkPolicy.KEEP, SyncSchedulePolicy.immediatePolicy)
    }

    @Test
    fun delayedReplace_updatesBackoffSchedule() {
        val wm = WorkManager.getInstance(appContext)
        SyncScheduler.scheduleDelayed(appContext, 60_000L, wm)
        SyncScheduler.scheduleDelayed(appContext, 5_000L, wm)

        val infos = wm.getWorkInfosForUniqueWork(SyncSchedulePolicy.UNIQUE_DELAYED).get()
        assertEquals(1, infos.size)
        assertEquals(ExistingWorkPolicy.REPLACE, SyncSchedulePolicy.delayedPolicy)
    }

    @Test
    fun emptyQueue_coordinator_doesNotSchedule() = runBlocking {
        val dao = mockk<OutboxDao>()
        coEvery { dao.countPendingOperations() } returns 0
        val coordinator = AndroidSyncCoordinator(appContext, dao)
        coordinator.ensurePendingSyncOnAppStart()
        kotlinx.coroutines.delay(150)
        val wm = WorkManager.getInstance(appContext)
        val infos = wm.getWorkInfosForUniqueWork(SyncSchedulePolicy.UNIQUE_IMMEDIATE).get()
        assertTrue(infos.isEmpty())
    }

    @Test
    fun enqueue_triggers_unique_immediate() {
        val dao = mockk<OutboxDao>(relaxed = true)
        val coordinator = AndroidSyncCoordinator(appContext, dao)
        coordinator.requestSyncAfterEnqueue()
        val wm = WorkManager.getInstance(appContext)
        val infos = wm.getWorkInfosForUniqueWork(SyncSchedulePolicy.UNIQUE_IMMEDIATE).get()
        assertEquals(1, infos.size)
        assertTrue(
            infos[0].state == WorkInfo.State.ENQUEUED ||
                infos[0].state == WorkInfo.State.RUNNING ||
                infos[0].state == WorkInfo.State.SUCCEEDED,
        )
    }

    @Test
    fun networkConstraint_present_on_request_for_reconnect_without_app_restart() {
        val request = SyncSchedulePolicy.createImmediateRequest()
        assertEquals(NetworkType.CONNECTED, request.workSpec.constraints.requiredNetworkType)
    }
}

class SyncOutcomeMapperTest {

    @Test
    fun authFailure_isTerminalFailure() {
        val result = SyncResult(stoppedReason = SyncResult.StopReason.AuthFailure)
        assertEquals(
            ListenableWorker.Result.failure().javaClass,
            SyncOutcomeMapper.toWorkerResult(result).javaClass,
        )
    }

    @Test
    fun cancelled_retries() {
        val result = SyncResult(stoppedReason = SyncResult.StopReason.Cancelled)
        assertEquals(
            ListenableWorker.Result.retry().javaClass,
            SyncOutcomeMapper.toWorkerResult(result).javaClass,
        )
    }

    @Test
    fun queueEmpty_orNull_success() {
        assertEquals(
            ListenableWorker.Result.success().javaClass,
            SyncOutcomeMapper.toWorkerResult(SyncResult(stoppedReason = SyncResult.StopReason.QueueEmpty))
                .javaClass,
        )
        assertEquals(
            ListenableWorker.Result.success().javaClass,
            SyncOutcomeMapper.toWorkerResult(SyncResult()).javaClass,
        )
    }

    @Test
    fun conflictAndFinal_doNotMapToRetry() {
        // SyncEngine leaves CONFLICT/FAILED_FINAL out of reclaimable set; worker success is correct.
        val result = SyncResult(conflicts = 1, failedFinal = 1)
        assertEquals(
            ListenableWorker.Result.success().javaClass,
            SyncOutcomeMapper.toWorkerResult(result).javaClass,
        )
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SyncWorkerLogicTest {

    private lateinit var appContext: android.content.Context

    @Before
    fun setUp() {
        appContext = RuntimeEnvironment.getApplication()
        WorkManagerTestInitHelper.initializeTestWorkManager(appContext)
    }

    private fun buildWorker(engine: SyncEngine, dao: OutboxDao): SyncWorker {
        val factory = object : WorkerFactory() {
            override fun createWorker(
                appContext: android.content.Context,
                workerClassName: String,
                workerParameters: WorkerParameters,
            ): ListenableWorker {
                return SyncWorker(appContext, workerParameters, engine, dao)
            }
        }
        return TestListenableWorkerBuilder.from(appContext, SyncWorker::class.java)
            .setWorkerFactory(factory)
            .build() as SyncWorker
    }

    @Test
    fun worker_invokes_syncEngine_flush() = runBlocking {
        val engine = mockk<SyncEngine>()
        val dao = mockk<OutboxDao>()
        coEvery { engine.flush() } returns SyncResult(attempted = 1, confirmed = 1)
        coEvery { dao.countPendingOperations() } returns 0

        val result = buildWorker(engine, dao).doWork()
        assertEquals(ListenableWorker.Result.success().javaClass, result.javaClass)
        coVerify(exactly = 1) { engine.flush() }
    }

    @Test
    fun emptyQueue_flush_still_called_once_no_extra_http_from_worker() = runBlocking {
        val engine = mockk<SyncEngine>()
        val dao = mockk<OutboxDao>()
        coEvery { engine.flush() } returns SyncResult(stoppedReason = SyncResult.StopReason.QueueEmpty)
        coEvery { dao.countPendingOperations() } returns 0

        buildWorker(engine, dao).doWork()
        coVerify(exactly = 1) { engine.flush() }
        // Worker itself never calls HTTP — only SyncEngine.
    }

    @Test
    fun authFailure_isTerminal_noReschedule() = runBlocking {
        val engine = mockk<SyncEngine>()
        val dao = mockk<OutboxDao>()
        coEvery { engine.flush() } returns SyncResult(stoppedReason = SyncResult.StopReason.AuthFailure)

        val result = buildWorker(engine, dao).doWork()
        assertEquals(ListenableWorker.Result.failure().javaClass, result.javaClass)
        coVerify(exactly = 0) { dao.countPendingOperations() }
    }

    @Test
    fun futureRetry_schedulesDelayedNotBusyLoop() = runBlocking {
        val now = System.currentTimeMillis()
        val engine = mockk<SyncEngine>()
        val dao = mockk<OutboxDao>()
        coEvery { engine.flush() } returns SyncResult()
        coEvery { dao.countPendingOperations() } returns 1
        coEvery { dao.getReadyToSend(any()) } returns emptyList()
        coEvery { dao.getEarliestNextRetryAtEpochMs(any()) } returns now + 30_000L
        coEvery { dao.getEarliestActiveLeaseUntilEpochMs(any()) } returns null

        val wm = WorkManager.getInstance(appContext)
        SyncScheduler.cancelAll(appContext, wm)

        buildWorker(engine, dao).doWork()

        val delayed = wm.getWorkInfosForUniqueWork(SyncSchedulePolicy.UNIQUE_DELAYED).get()
        assertEquals(1, delayed.size)
        coVerify { dao.getEarliestNextRetryAtEpochMs(any()) }
    }

    @Test
    fun inProgress_activeLease_schedulesDelayedUntilExpiry() = runBlocking {
        val now = System.currentTimeMillis()
        val engine = mockk<SyncEngine>()
        val dao = mockk<OutboxDao>()
        coEvery { engine.flush() } returns SyncResult(stoppedReason = SyncResult.StopReason.QueueEmpty)
        coEvery { dao.countPendingOperations() } returns 1
        coEvery { dao.getReadyToSend(any()) } returns emptyList()
        coEvery { dao.getEarliestNextRetryAtEpochMs(any()) } returns null
        coEvery { dao.getEarliestActiveLeaseUntilEpochMs(any()) } returns now + 40_000L

        val wm = WorkManager.getInstance(appContext)
        SyncScheduler.cancelAll(appContext, wm)

        buildWorker(engine, dao).doWork()

        val delayed = wm.getWorkInfosForUniqueWork(SyncSchedulePolicy.UNIQUE_DELAYED).get()
        assertEquals(1, delayed.size)
        coVerify { dao.getEarliestActiveLeaseUntilEpochMs(any()) }
        coVerify(exactly = 0) { dao.insert(any()) }
    }

    @Test
    fun emptyQueue_doesNotScheduleDelayed() = runBlocking {
        val engine = mockk<SyncEngine>()
        val dao = mockk<OutboxDao>()
        coEvery { engine.flush() } returns SyncResult(stoppedReason = SyncResult.StopReason.QueueEmpty)
        coEvery { dao.countPendingOperations() } returns 0

        val wm = WorkManager.getInstance(appContext)
        SyncScheduler.cancelAll(appContext, wm)

        buildWorker(engine, dao).doWork()

        val delayed = wm.getWorkInfosForUniqueWork(SyncSchedulePolicy.UNIQUE_DELAYED).get()
        assertTrue(delayed.isEmpty())
        coVerify(exactly = 0) { dao.getEarliestActiveLeaseUntilEpochMs(any()) }
    }

    @Test
    fun cancellation_returnsRetry() = runBlocking {
        val engine = mockk<SyncEngine>()
        val dao = mockk<OutboxDao>(relaxed = true)
        coEvery { engine.flush() } throws kotlinx.coroutines.CancellationException("stopped")

        val result = buildWorker(engine, dao).doWork()
        assertEquals(ListenableWorker.Result.retry().javaClass, result.javaClass)
    }

    @Test
    fun worker_doesNotCreateOutboxRows() = runBlocking {
        val engine = mockk<SyncEngine>()
        val dao = mockk<OutboxDao>(relaxed = true)
        coEvery { engine.flush() } returns SyncResult(confirmed = 1)
        coEvery { dao.countPendingOperations() } returns 0

        buildWorker(engine, dao).doWork()
        coVerify(exactly = 0) { dao.insert(any<OutboxOperationEntity>()) }
    }
}
