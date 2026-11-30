package ru.vkysno.app.core.work

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ListenableWorker
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import ru.vkysno.app.domain.model.AppError
import ru.vkysno.app.domain.repository.DeviceRepository
import ru.vkysno.app.domain.repository.Result as DomainResult
import java.util.concurrent.TimeUnit

/**
 * Periodic device heartbeat. Scheduling goes through [HeartbeatScheduler]
 * with [ExistingPeriodicWorkPolicy.KEEP] so restarts do not create duplicates.
 */
@HiltWorker
class HeartbeatWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val deviceRepository: DeviceRepository,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): ListenableWorker.Result =
        HeartbeatOutcomeMapper.toWorkerResult(deviceRepository.sendHeartbeat())

    companion object {
        const val UNIQUE_NAME = HeartbeatSchedulePolicy.UNIQUE_NAME
    }
}

object HeartbeatSchedulePolicy {
    const val UNIQUE_NAME = "vkysno_device_heartbeat"
    const val INTERVAL_MINUTES = 15L
    val existingWorkPolicy: ExistingPeriodicWorkPolicy = ExistingPeriodicWorkPolicy.KEEP

    fun createRequest() =
        PeriodicWorkRequestBuilder<HeartbeatWorker>(INTERVAL_MINUTES, TimeUnit.MINUTES)
            .build()
}

object HeartbeatOutcomeMapper {
    fun toWorkerResult(outcome: DomainResult<Unit>): ListenableWorker.Result {
        return when (outcome) {
            is DomainResult.Success -> ListenableWorker.Result.success()
            is DomainResult.Failure -> when (outcome.error) {
                // Revoked / invalid device auth — do not spin forever.
                AppError.Unauthorized -> ListenableWorker.Result.failure()
                else -> ListenableWorker.Result.retry()
            }
        }
    }
}

/**
 * Ensures a single unique periodic heartbeat. Safe to call on every cold start.
 */
object HeartbeatScheduler {
    fun ensureScheduled(context: Context, workManager: WorkManager = WorkManager.getInstance(context)) {
        workManager.enqueueUniquePeriodicWork(
            HeartbeatSchedulePolicy.UNIQUE_NAME,
            HeartbeatSchedulePolicy.existingWorkPolicy,
            HeartbeatSchedulePolicy.createRequest(),
        )
    }

    fun cancel(context: Context, workManager: WorkManager = WorkManager.getInstance(context)) {
        workManager.cancelUniqueWork(HeartbeatSchedulePolicy.UNIQUE_NAME)
    }

    /** @deprecated Use [ensureScheduled]. */
    fun enqueue(context: Context) = ensureScheduled(context)
}
