package ru.vkysno.app.core.work

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import ru.vkysno.app.domain.repository.DeviceRepository
import ru.vkysno.app.domain.repository.Result
import java.util.concurrent.TimeUnit

/**
 * Foundation for periodic device heartbeat. Not scheduled aggressively —
 * callers opt in via [HeartbeatScheduler]. UI must not block on this work.
 */
@HiltWorker
class HeartbeatWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val deviceRepository: DeviceRepository,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        return when (deviceRepository.sendHeartbeat()) {
            is ru.vkysno.app.domain.repository.Result.Success -> Result.success()
            is ru.vkysno.app.domain.repository.Result.Failure -> Result.retry()
        }
    }

    companion object {
        const val UNIQUE_NAME = "vkysno_device_heartbeat"
    }
}

object HeartbeatScheduler {
    fun enqueue(context: Context) {
        val request = PeriodicWorkRequestBuilder<HeartbeatWorker>(15, TimeUnit.MINUTES)
            .build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            HeartbeatWorker.UNIQUE_NAME,
            ExistingPeriodicWorkPolicy.KEEP,
            request,
        )
    }

    fun cancel(context: Context) {
        WorkManager.getInstance(context).cancelUniqueWork(HeartbeatWorker.UNIQUE_NAME)
    }
}
