package ru.vkysno.app.core.work

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import ru.vkysno.app.core.database.OutboxDao
import ru.vkysno.app.core.sync.SyncEngine
import ru.vkysno.app.core.sync.SyncResult
import java.util.concurrent.TimeUnit

/**
 * Background Outbox push. Only calls [SyncEngine.flush] — never sends HTTP itself.
 *
 * Network constraint is [NetworkType.CONNECTED] (any network, including LAN without internet).
 */
@HiltWorker
class SyncWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val syncEngine: SyncEngine,
    private val outboxDao: OutboxDao,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): ListenableWorker.Result {
        if (isStopped) {
            return ListenableWorker.Result.retry()
        }
        val result = try {
            syncEngine.flush()
        } catch (_: kotlinx.coroutines.CancellationException) {
            return ListenableWorker.Result.retry()
        }

        val mapped = SyncOutcomeMapper.toWorkerResult(result)
        if (mapped is ListenableWorker.Result.Failure) {
            return mapped
        }

        // Schedule deferred retry for backoff without busy-looping WorkManager.
        val now = System.currentTimeMillis()
        val pending = outboxDao.countPendingOperations()
        if (pending > 0) {
            val ready = outboxDao.getReadyToSend(now)
            if (ready.isEmpty()) {
                val nextAt = outboxDao.getEarliestNextRetryAtEpochMs(now)
                if (nextAt != null && nextAt > now) {
                    SyncScheduler.scheduleDelayed(
                        applicationContext,
                        delayMs = (nextAt - now).coerceAtLeast(1L),
                    )
                }
            } else if (result.stoppedReason != SyncResult.StopReason.AuthFailure) {
                // Ready work remains (e.g. transient stop) — ask for another pass.
                SyncScheduler.requestSync(applicationContext)
            }
        }
        return mapped
    }
}

object SyncSchedulePolicy {
    const val UNIQUE_IMMEDIATE = "vkysno_outbox_sync"
    const val UNIQUE_DELAYED = "vkysno_outbox_sync_delayed"
    val immediatePolicy: ExistingWorkPolicy = ExistingWorkPolicy.KEEP
    val delayedPolicy: ExistingWorkPolicy = ExistingWorkPolicy.REPLACE

    /** LAN-capable: Wi-Fi / Ethernet without Internet still satisfies CONNECTED. */
    fun networkConstraints(): Constraints =
        Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

    fun createImmediateRequest() =
        OneTimeWorkRequestBuilder<SyncWorker>()
            .setConstraints(networkConstraints())
            .addTag(UNIQUE_IMMEDIATE)
            .build()

    fun createDelayedRequest(delayMs: Long) =
        OneTimeWorkRequestBuilder<SyncWorker>()
            .setConstraints(networkConstraints())
            .setInitialDelay(delayMs.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
            .addTag(UNIQUE_DELAYED)
            .build()
}

object SyncOutcomeMapper {
    fun toWorkerResult(result: SyncResult): ListenableWorker.Result {
        return when (result.stoppedReason) {
            SyncResult.StopReason.AuthFailure -> ListenableWorker.Result.failure()
            SyncResult.StopReason.Cancelled -> ListenableWorker.Result.retry()
            SyncResult.StopReason.QueueEmpty,
            null,
            -> ListenableWorker.Result.success()
        }
    }
}

/**
 * Unique WorkManager scheduling for Outbox sync.
 * Safe to call after every enqueue and on app start.
 */
object SyncScheduler {
    fun requestSync(context: Context, workManager: WorkManager = WorkManager.getInstance(context)) {
        workManager.enqueueUniqueWork(
            SyncSchedulePolicy.UNIQUE_IMMEDIATE,
            SyncSchedulePolicy.immediatePolicy,
            SyncSchedulePolicy.createImmediateRequest(),
        )
    }

    fun scheduleDelayed(
        context: Context,
        delayMs: Long,
        workManager: WorkManager = WorkManager.getInstance(context),
    ) {
        if (delayMs <= 0L) {
            requestSync(context, workManager)
            return
        }
        workManager.enqueueUniqueWork(
            SyncSchedulePolicy.UNIQUE_DELAYED,
            SyncSchedulePolicy.delayedPolicy,
            SyncSchedulePolicy.createDelayedRequest(delayMs),
        )
    }

    fun cancelAll(context: Context, workManager: WorkManager = WorkManager.getInstance(context)) {
        workManager.cancelUniqueWork(SyncSchedulePolicy.UNIQUE_IMMEDIATE)
        workManager.cancelUniqueWork(SyncSchedulePolicy.UNIQUE_DELAYED)
    }
}
