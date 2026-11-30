package ru.vkysno.app.core.work

import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ListenableWorker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.vkysno.app.domain.model.AppError
import ru.vkysno.app.domain.repository.Result

class HeartbeatSchedulePolicyTest {

    @Test
    fun `interval is at least 15 minutes and uses KEEP to prevent duplicates`() {
        assertTrue(HeartbeatSchedulePolicy.INTERVAL_MINUTES >= 15L)
        assertEquals(ExistingPeriodicWorkPolicy.KEEP, HeartbeatSchedulePolicy.existingWorkPolicy)
        assertEquals("vkysno_device_heartbeat", HeartbeatSchedulePolicy.UNIQUE_NAME)
    }

    @Test
    fun `unauthorized stops retries while network errors retry`() {
        assertEquals(
            ListenableWorker.Result.failure(),
            HeartbeatOutcomeMapper.toWorkerResult(Result.Failure(AppError.Unauthorized)),
        )
        assertEquals(
            ListenableWorker.Result.retry(),
            HeartbeatOutcomeMapper.toWorkerResult(Result.Failure(AppError.Timeout)),
        )
        assertEquals(
            ListenableWorker.Result.success(),
            HeartbeatOutcomeMapper.toWorkerResult(Result.Success(Unit)),
        )
    }
}
