package ru.vkysno.app.core.sync

import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import ru.vkysno.app.core.database.LocalOrderDao
import ru.vkysno.app.core.database.LocalOrderSyncStatus
import ru.vkysno.app.core.database.OutboxDao
import ru.vkysno.app.core.database.OutboxOperationEntity
import ru.vkysno.app.core.database.OutboxOperationType
import ru.vkysno.app.core.database.OutboxStatus
import ru.vkysno.app.core.database.SyncStateDao
import ru.vkysno.app.core.database.SyncStateEntity
import ru.vkysno.app.core.database.VkysnoDatabase
import ru.vkysno.app.data.remote.dto.OrderDto
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Sole Outbox push engine for this Android process.
 *
 * - Process-wide [mutex] held from claim through HTTP + Room persist.
 * - Outbox + LocalOrder mirrors persist in one Room transaction.
 * - Cancellation during/after HTTP persists UNKNOWN_RESULT under [NonCancellable].
 */
@Singleton
class SyncEngine @Inject constructor(
    private val database: VkysnoDatabase,
    private val outboxDao: OutboxDao,
    private val localOrderDao: LocalOrderDao,
    private val syncStateDao: SyncStateDao,
    private val httpSender: OutboxHttpSender,
    private val clock: SyncClock,
) {
    private val mutex = Mutex()
    private val recoveredThisProcess = AtomicBoolean(false)
    private val executorId: String = "sync-engine-${UUID.randomUUID()}"

    /**
     * OkHttp connect=10s, read=15s, write=15s → lease must exceed a full call.
     * 60s matches OFFLINE_SYNC_ARCHITECTURE §5.4 and leaves headroom.
     */
    val leaseDurationMs: Long = DEFAULT_LEASE_MS

    suspend fun flush(): SyncResult = mutex.withLock {
        var result = SyncResult()
        val now = clock.nowEpochMs()

        if (recoveredThisProcess.compareAndSet(false, true)) {
            val recovered = outboxDao.recoverStaleInProgress(now)
            result = result.copy(recoveredStale = recovered)
        }

        ensureSyncState()

        try {
            while (true) {
                val tick = clock.nowEpochMs()
                val ready = outboxDao.getReadyToSend(tick)
                if (ready.isEmpty()) {
                    result = result.copy(
                        stoppedReason = result.stoppedReason ?: SyncResult.StopReason.QueueEmpty,
                    )
                    break
                }

                var progressed = false
                for (candidate in ready) {
                    val leaseUntil = tick + leaseDurationMs
                    val claimed = outboxDao.tryClaim(
                        operationId = candidate.operationId,
                        nowEpochMs = tick,
                        claimedBy = executorId,
                        leaseUntilEpochMs = leaseUntil,
                    ) ?: continue

                    progressed = true
                    result = result.copy(attempted = result.attempted + 1)

                    val attempt = try {
                        httpSender.send(claimed, tick)
                    } catch (e: CancellationException) {
                        withContext(NonCancellable) {
                            persistDispositionSafely(
                                claimed = claimed,
                                disposition = OutboxSendDisposition.UnknownResult(
                                    retryCount = claimed.retryCount,
                                    nextRetryAtEpochMs = tick,
                                    lastError = "CANCELLED",
                                ),
                                orderDto = null,
                                nowEpochMs = tick,
                            )
                        }
                        result = result.copy(stoppedReason = SyncResult.StopReason.Cancelled)
                        throw e
                    }

                    val persistedDisposition = withContext(NonCancellable) {
                        persistDispositionSafely(
                            claimed = claimed,
                            disposition = attempt.disposition,
                            orderDto = attempt.orderDto,
                            nowEpochMs = tick,
                        )
                    }
                    result = result.accumulate(persistedDisposition)

                    if (persistedDisposition.stopFlush) {
                        result = result.copy(stoppedReason = SyncResult.StopReason.AuthFailure)
                        syncStateDao.setLastSyncError(persistedDisposition.toOutboxStatus().name)
                        return@withLock result
                    }

                    // One HTTP per loop iteration; re-query ready set (deps may unlock).
                    break
                }

                if (!progressed) {
                    result = result.copy(
                        stoppedReason = result.stoppedReason ?: SyncResult.StopReason.QueueEmpty,
                    )
                    break
                }
            }

            if (result.confirmed > 0) {
                syncStateDao.setLastSuccessfulPush(clock.nowEpochMs())
                syncStateDao.setLastSyncError(null)
            }
            result
        } catch (e: CancellationException) {
            throw e
        }
    }

    private suspend fun ensureSyncState() {
        if (syncStateDao.get() == null) {
            syncStateDao.upsert(SyncStateEntity())
        }
    }

    /**
     * Atomically updates Outbox + LocalOrder mirror.
     * On missing LocalOrder when a mirror update is required, rolls back and stores UNKNOWN_RESULT.
     */
    private suspend fun persistDispositionSafely(
        claimed: OutboxOperationEntity,
        disposition: OutboxSendDisposition,
        orderDto: OrderDto?,
        nowEpochMs: Long,
    ): OutboxSendDisposition {
        return try {
            persistDispositionAtomic(claimed, disposition, orderDto, nowEpochMs)
            disposition
        } catch (_: LocalMirrorMissingException) {
            val fallback = OutboxSendDisposition.UnknownResult(
                retryCount = claimed.retryCount + 1,
                nextRetryAtEpochMs = SyncBackoff.nextRetryAtEpochMs(nowEpochMs, claimed.retryCount + 1),
                lastError = "LOCAL_MIRROR_MISSING: entity=${claimed.entityId}",
            )
            // Outbox still IN_PROGRESS after rollback — clear claim without local mirror.
            persistOutboxOnly(claimed, fallback)
            fallback
        }
    }

    private suspend fun persistDispositionAtomic(
        claimed: OutboxOperationEntity,
        disposition: OutboxSendDisposition,
        orderDto: OrderDto?,
        nowEpochMs: Long,
    ) {
        database.withTransaction {
            writeOutboxState(claimed, disposition)
            when (claimed.operationType) {
                OutboxOperationType.ORDER_CREATE -> applyCreateSideEffects(
                    claimed = claimed,
                    disposition = disposition,
                    orderDto = orderDto,
                    nowEpochMs = nowEpochMs,
                )
                OutboxOperationType.ORDER_CONFIRM_PAYMENT -> applyPaymentSideEffects(
                    claimed = claimed,
                    disposition = disposition,
                    orderDto = orderDto,
                    nowEpochMs = nowEpochMs,
                )
                OutboxOperationType.KITCHEN_ITEM_STATUS -> Unit
            }
        }
    }

    private suspend fun persistOutboxOnly(
        claimed: OutboxOperationEntity,
        disposition: OutboxSendDisposition,
    ) {
        database.withTransaction {
            writeOutboxState(claimed, disposition)
        }
    }

    private suspend fun writeOutboxState(
        claimed: OutboxOperationEntity,
        disposition: OutboxSendDisposition,
    ) {
        val status = disposition.toOutboxStatus()
        val retryCount = when (disposition) {
            is OutboxSendDisposition.Confirmed -> claimed.retryCount
            is OutboxSendDisposition.RetryWait -> disposition.retryCount
            is OutboxSendDisposition.UnknownResult -> disposition.retryCount
            is OutboxSendDisposition.AuthBlocked -> disposition.retryCount
            is OutboxSendDisposition.Conflict -> claimed.retryCount
            is OutboxSendDisposition.FailedFinal -> claimed.retryCount
        }
        val nextRetry = when (disposition) {
            is OutboxSendDisposition.RetryWait -> disposition.nextRetryAtEpochMs
            is OutboxSendDisposition.UnknownResult -> disposition.nextRetryAtEpochMs
            is OutboxSendDisposition.AuthBlocked -> disposition.nextRetryAtEpochMs
            else -> null
        }
        val lastError = when (disposition) {
            is OutboxSendDisposition.Confirmed -> null
            is OutboxSendDisposition.RetryWait -> disposition.lastError
            is OutboxSendDisposition.UnknownResult -> disposition.lastError
            is OutboxSendDisposition.Conflict -> disposition.lastError
            is OutboxSendDisposition.FailedFinal -> disposition.lastError
            is OutboxSendDisposition.AuthBlocked -> disposition.lastError
        }
        val serverResult = when (disposition) {
            is OutboxSendDisposition.Confirmed -> disposition.serverResultJson
            is OutboxSendDisposition.Conflict -> disposition.serverResultJson
            else -> null
        }

        val rows = outboxDao.updateState(
            operationId = claimed.operationId,
            status = status,
            retryCount = retryCount,
            nextRetryAtEpochMs = nextRetry,
            lastError = lastError,
            serverResult = serverResult,
            claimedAtEpochMs = null,
            claimedBy = null,
            leaseUntilEpochMs = null,
        )
        if (rows != 1) {
            error("Outbox updateState rows=$rows for ${claimed.operationId}")
        }
    }

    private suspend fun applyCreateSideEffects(
        claimed: OutboxOperationEntity,
        disposition: OutboxSendDisposition,
        orderDto: OrderDto?,
        nowEpochMs: Long,
    ) {
        when (disposition) {
            is OutboxSendDisposition.Confirmed -> {
                val dto = orderDto
                    ?: throw LocalMirrorMissingException("missing OrderDto for create confirm")
                // Create success must not imply payment.
                val rows = localOrderDao.updateServerAck(
                    orderUuid = claimed.entityId,
                    serverNumber = dto.number,
                    serverTotalKopecks = dto.total,
                    syncStatus = LocalOrderSyncStatus.SYNCED,
                    updatedAtEpochMs = nowEpochMs,
                )
                if (rows != 1) throw LocalMirrorMissingException(claimed.entityId)
            }
            is OutboxSendDisposition.Conflict -> {
                val rows = localOrderDao.updateSyncStatus(
                    orderUuid = claimed.entityId,
                    status = LocalOrderSyncStatus.CONFLICT,
                    updatedAtEpochMs = nowEpochMs,
                )
                if (rows != 1) throw LocalMirrorMissingException(claimed.entityId)
            }
            is OutboxSendDisposition.FailedFinal -> {
                val rows = localOrderDao.updateSyncStatus(
                    orderUuid = claimed.entityId,
                    status = LocalOrderSyncStatus.FAILED_FINAL,
                    updatedAtEpochMs = nowEpochMs,
                )
                if (rows != 1) throw LocalMirrorMissingException(claimed.entityId)
            }
            else -> Unit
        }
    }

    private suspend fun applyPaymentSideEffects(
        claimed: OutboxOperationEntity,
        disposition: OutboxSendDisposition,
        orderDto: OrderDto?,
        nowEpochMs: Long,
    ) {
        if (disposition !is OutboxSendDisposition.Confirmed) return
        val dto = orderDto
            ?: throw LocalMirrorMissingException("missing OrderDto for payment confirm")
        val rows = localOrderDao.updatePaymentMirror(
            orderUuid = claimed.entityId,
            paymentStatus = dto.paymentStatus,
            serverNumber = dto.number,
            serverTotalKopecks = dto.total,
            updatedAtEpochMs = nowEpochMs,
        )
        if (rows != 1) throw LocalMirrorMissingException(claimed.entityId)
    }

    private fun SyncResult.accumulate(disposition: OutboxSendDisposition): SyncResult =
        when (disposition) {
            is OutboxSendDisposition.Confirmed -> copy(confirmed = confirmed + 1)
            is OutboxSendDisposition.RetryWait,
            is OutboxSendDisposition.UnknownResult,
            is OutboxSendDisposition.AuthBlocked,
            -> copy(retryScheduled = retryScheduled + 1)
            is OutboxSendDisposition.Conflict -> copy(conflicts = conflicts + 1)
            is OutboxSendDisposition.FailedFinal -> copy(failedFinal = failedFinal + 1)
        }

    private class LocalMirrorMissingException(message: String) : Exception(message)

    companion object {
        const val DEFAULT_LEASE_MS: Long = 60_000L
    }
}
