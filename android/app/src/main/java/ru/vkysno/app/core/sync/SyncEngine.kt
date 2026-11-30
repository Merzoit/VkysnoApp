package ru.vkysno.app.core.sync

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import ru.vkysno.app.core.database.LocalOrderDao
import ru.vkysno.app.core.database.LocalOrderSyncStatus
import ru.vkysno.app.core.database.OutboxDao
import ru.vkysno.app.core.database.OutboxOperationEntity
import ru.vkysno.app.core.database.OutboxOperationType
import ru.vkysno.app.core.database.OutboxStatus
import ru.vkysno.app.core.database.SyncStateDao
import ru.vkysno.app.core.database.SyncStateEntity
import ru.vkysno.app.data.remote.dto.OrderDto
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Sole Outbox push engine for this Android process.
 *
 * - Process-wide [mutex] held from claim through HTTP + Room persist.
 * - Sequential sends only (including independent ops).
 * - Retries keep operationId + payload + payloadHash.
 * - Stale IN_PROGRESS recovery runs under the same mutex before first send in a process.
 *
 * WorkManager / connectivity / UI enqueue are out of scope for stage 6.3.
 */
@Singleton
class SyncEngine @Inject constructor(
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
                        // Leave reclaimable without minting a new operation id.
                        persistDisposition(
                            claimed,
                            OutboxSendDisposition.UnknownResult(
                                retryCount = claimed.retryCount,
                                nextRetryAtEpochMs = tick,
                                lastError = "CANCELLED",
                            ),
                            orderDto = null,
                            nowEpochMs = tick,
                        )
                        result = result.copy(stoppedReason = SyncResult.StopReason.Cancelled)
                        throw e
                    }

                    persistDisposition(
                        claimed,
                        attempt.disposition,
                        orderDto = attempt.orderDto,
                        nowEpochMs = tick,
                    )
                    result = result.accumulate(attempt.disposition)

                    if (attempt.disposition.stopFlush) {
                        result = result.copy(stoppedReason = SyncResult.StopReason.AuthFailure)
                        syncStateDao.setLastSyncError(attempt.disposition.toOutboxStatus().name)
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

    private suspend fun persistDisposition(
        claimed: OutboxOperationEntity,
        disposition: OutboxSendDisposition,
        orderDto: OrderDto?,
        nowEpochMs: Long,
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

        outboxDao.updateState(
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
            OutboxOperationType.KITCHEN_ITEM_STATUS -> Unit // no kitchen mirror table in 6.3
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
                val dto = orderDto ?: return
                // Create success must not imply payment.
                localOrderDao.updateServerAck(
                    orderUuid = claimed.entityId,
                    serverNumber = dto.number,
                    serverTotalKopecks = dto.total,
                    syncStatus = LocalOrderSyncStatus.SYNCED,
                    updatedAtEpochMs = nowEpochMs,
                )
            }
            is OutboxSendDisposition.Conflict -> {
                if (disposition.lastError.startsWith("PRICE_CONFLICT") ||
                    disposition.lastError.startsWith("MENU_VERSION_STALE")
                ) {
                    localOrderDao.updateSyncStatus(
                        orderUuid = claimed.entityId,
                        status = LocalOrderSyncStatus.CONFLICT,
                        updatedAtEpochMs = nowEpochMs,
                    )
                }
            }
            is OutboxSendDisposition.FailedFinal -> {
                localOrderDao.updateSyncStatus(
                    orderUuid = claimed.entityId,
                    status = LocalOrderSyncStatus.FAILED_FINAL,
                    updatedAtEpochMs = nowEpochMs,
                )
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
        val dto = orderDto ?: return
        localOrderDao.updatePaymentMirror(
            orderUuid = claimed.entityId,
            paymentStatus = dto.paymentStatus,
            serverNumber = dto.number,
            serverTotalKopecks = dto.total,
            updatedAtEpochMs = nowEpochMs,
        )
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

    companion object {
        const val DEFAULT_LEASE_MS: Long = 60_000L
    }
}
