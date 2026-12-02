package ru.vkysno.app.core.sync

import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import ru.vkysno.app.core.database.KitchenItemDao
import ru.vkysno.app.core.database.CustomerSyncStatus
import ru.vkysno.app.core.database.KitchenItemEntity
import ru.vkysno.app.core.database.LocalOrderDao
import ru.vkysno.app.core.database.LocalOrderSyncStatus
import ru.vkysno.app.core.database.OutboxDao
import ru.vkysno.app.core.database.OutboxOperationEntity
import ru.vkysno.app.core.database.OutboxOperationType
import ru.vkysno.app.core.database.OutboxStatus
import ru.vkysno.app.core.database.OutboxTargetKind
import ru.vkysno.app.core.database.RegisteredDeviceDao
import ru.vkysno.app.core.database.SyncStateDao
import ru.vkysno.app.core.database.SyncStateEntity
import ru.vkysno.app.core.database.VkysnoDatabase
import ru.vkysno.app.data.remote.dto.KitchenItemDto
import ru.vkysno.app.data.remote.dto.OrderDto
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Sole Outbox push engine for this Android process.
 *
 * - Process-wide [mutex] held from claim through HTTP + Room persist.
 * - Outbox + LocalOrder / kitchen_task_cache mirrors persist in one Room transaction.
 * - Cancellation during/after HTTP persists UNKNOWN_RESULT under [NonCancellable].
 */
@Singleton
class SyncEngine @Inject constructor(
    private val database: VkysnoDatabase,
    private val outboxDao: OutboxDao,
    private val localOrderDao: LocalOrderDao,
    private val kitchenItemDao: KitchenItemDao,
    private val deviceDao: RegisteredDeviceDao,
    private val syncStateDao: SyncStateDao,
    private val httpSender: OutboxHttpSender,
    private val kitchenPayloadFactory: KitchenStatusPayloadFactory,
    private val taskOutboxLinker: KitchenTaskOutboxLinker,
    private val clock: SyncClock,
) {
    private val mutex = Mutex()
    private val executorId: String = "sync-engine-${UUID.randomUUID()}"

    /**
     * OkHttp connect=10s, read=15s, write=15s → lease must exceed a full call.
     * 60s matches OFFLINE_SYNC_ARCHITECTURE §5.4 and leaves headroom.
     */
    val leaseDurationMs: Long = DEFAULT_LEASE_MS

    suspend fun flush(): SyncResult = mutex.withLock {
        var result = SyncResult()
        val now = clock.nowEpochMs()

        // Every flush: reclaim expired IN_PROGRESS (process death / lease wait).
        // Cheap no-op when none stale; required so WorkManager delayed lease wake-ups work
        // within the same process after the first flush already ran.
        val recovered = outboxDao.recoverStaleInProgress(now)
        if (recovered > 0) {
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
                        val customerScoped = claimed.operationType == OutboxOperationType.CUSTOMER_REGISTER ||
                            (claimed.operationType == OutboxOperationType.ORDER_CREATE && claimed.dependsOnOperationId != null)
                        if (customerScoped && deviceDao.get()?.id != claimed.deviceId) {
                            OutboxHttpSender.HttpAttempt(OutboxSendDisposition.FailedFinal("CUSTOMER_DEVICE_CHANGED"))
                        } else {
                            httpSender.send(claimed, tick)
                        }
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
                                kitchenItemDto = null,
                                nowEpochMs = tick,
                            )
                        }
                        result = result.copy(stoppedReason = SyncResult.StopReason.Cancelled)
                        throw e
                    }

                    val effective = refineKitchenDisposition(claimed, attempt.disposition, attempt.kitchenItemDto)

                    val persistedDisposition = withContext(NonCancellable) {
                        persistDispositionSafely(
                            claimed = claimed,
                            disposition = effective,
                            orderDto = attempt.orderDto,
                            kitchenItemDto = attempt.kitchenItemDto,
                            nowEpochMs = tick,
                            customerAttempt = attempt,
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

    /**
     * 2xx alone is not enough: kitchen body must confirm expected status and task/item identity.
     */
    private suspend fun refineKitchenDisposition(
        claimed: OutboxOperationEntity,
        disposition: OutboxSendDisposition,
        kitchenItemDto: KitchenItemDto?,
    ): OutboxSendDisposition {
        if (claimed.operationType != OutboxOperationType.KITCHEN_ITEM_STATUS) return disposition
        if (disposition !is OutboxSendDisposition.Confirmed) return disposition
        val dto = kitchenItemDto
            ?: return OutboxSendDisposition.Conflict(
                lastError = "KITCHEN_RESPONSE_MISSING",
                serverResultJson = disposition.serverResultJson,
            )
        val expected = kitchenPayloadFactory.fromJson(claimed.payload)?.status
        val actual = dto.status
        if (expected == null || !expected.equals(actual, ignoreCase = true)) {
            return OutboxSendDisposition.Conflict(
                lastError = "KITCHEN_STATUS_MISMATCH: expected=$expected actual=$actual",
                serverResultJson = disposition.serverResultJson,
            )
        }
        when (claimed.targetKind) {
            OutboxTargetKind.KITCHEN_TASK -> {
                val responseTaskId = dto.resolvedTaskId()
                if (responseTaskId != claimed.entityId ||
                    (dto.taskId != null && dto.taskId != claimed.entityId) ||
                    dto.id != claimed.entityId
                ) {
                    return OutboxSendDisposition.Conflict(
                        lastError = "KITCHEN_TASK_ID_MISMATCH: expected=${claimed.entityId} " +
                            "id=${dto.id} task_id=${dto.taskId}",
                        serverResultJson = disposition.serverResultJson,
                    )
                }
            }
            OutboxTargetKind.LEGACY_ITEM -> {
                val orderItemId = dto.resolvedOrderItemId()
                if (orderItemId != null && orderItemId != claimed.entityId) {
                    return OutboxSendDisposition.Conflict(
                        lastError = "KITCHEN_ORDER_ITEM_ID_MISMATCH: expected=${claimed.entityId} " +
                            "order_item_id=$orderItemId",
                        serverResultJson = disposition.serverResultJson,
                    )
                }
                // Explicit task_id only — never treat dto.id as explicit for legacy.
                val explicitTaskId = dto.explicitTaskId()
                if (explicitTaskId != null) {
                    val local = kitchenItemDao.getById(explicitTaskId)
                        ?: return OutboxSendDisposition.Conflict(
                            lastError = "KITCHEN_LEGACY_TASK_UNKNOWN: task_id=$explicitTaskId",
                            serverResultJson = disposition.serverResultJson,
                        )
                    if (local.orderItemId.isNotBlank() &&
                        local.orderItemId != claimed.entityId
                    ) {
                        return OutboxSendDisposition.Conflict(
                            lastError = "KITCHEN_LEGACY_TASK_ORDER_ITEM_MISMATCH: " +
                                "legacy=${claimed.entityId} localOrderItem=${local.orderItemId} " +
                                "taskId=${local.taskId}",
                            serverResultJson = disposition.serverResultJson,
                        )
                    }
                    val responseStation = dto.kitchenStationCode?.takeIf { it.isNotBlank() }
                    if (responseStation != null &&
                        local.stationCode.isNotBlank() &&
                        responseStation != local.stationCode
                    ) {
                        return OutboxSendDisposition.Conflict(
                            lastError = "KITCHEN_LEGACY_STATION_MISMATCH: " +
                                "response=$responseStation local=${local.stationCode}",
                            serverResultJson = disposition.serverResultJson,
                        )
                    }
                } else {
                    // No explicit task_id: if locals exist for this OrderItem but none
                    // match responseStation → CONFLICT (works for 1 or N local tasks).
                    // Empty local cache → leave to mirror-missing path (not station mismatch).
                    val responseStation = dto.kitchenStationCode?.takeIf { it.isNotBlank() }
                    if (responseStation != null) {
                        val locals = kitchenItemDao.getByOrderItemId(claimed.entityId)
                        if (locals.isNotEmpty() &&
                            locals.none { it.stationCode == responseStation }
                        ) {
                            return OutboxSendDisposition.Conflict(
                                lastError = "KITCHEN_LEGACY_STATION_MISMATCH: " +
                                    "response=$responseStation " +
                                    "localStations=${locals.map { it.stationCode }}",
                                serverResultJson = disposition.serverResultJson,
                            )
                        }
                    }
                }
            }
        }
        return disposition
    }

    private suspend fun ensureSyncState() {
        if (syncStateDao.get() == null) {
            syncStateDao.upsert(SyncStateEntity())
        }
    }

    /**
     * Atomically updates Outbox + LocalOrder / kitchen_task_cache mirrors.
     * On missing mirror when required, rolls back and stores UNKNOWN_RESULT.
     */
    private suspend fun persistDispositionSafely(
        claimed: OutboxOperationEntity,
        disposition: OutboxSendDisposition,
        orderDto: OrderDto?,
        kitchenItemDto: KitchenItemDto?,
        nowEpochMs: Long,
        customerAttempt: OutboxHttpSender.HttpAttempt? = null,
    ): OutboxSendDisposition {
        return try {
            persistDispositionAtomic(claimed, disposition, orderDto, kitchenItemDto, nowEpochMs, customerAttempt)
            disposition
        } catch (_: LocalMirrorMissingException) {
            val fallback = OutboxSendDisposition.UnknownResult(
                retryCount = claimed.retryCount + 1,
                nextRetryAtEpochMs = SyncBackoff.nextRetryAtEpochMs(nowEpochMs, claimed.retryCount + 1),
                lastError = "LOCAL_MIRROR_MISSING: entity=${claimed.entityId}",
            )
            persistOutboxOnly(claimed, fallback)
            fallback
        }
    }

    private suspend fun persistDispositionAtomic(
        claimed: OutboxOperationEntity,
        disposition: OutboxSendDisposition,
        orderDto: OrderDto?,
        kitchenItemDto: KitchenItemDto?,
        nowEpochMs: Long,
        customerAttempt: OutboxHttpSender.HttpAttempt?,
    ) {
        database.withTransaction {
            writeOutboxState(claimed, disposition)
            when (claimed.operationType) {
                OutboxOperationType.CUSTOMER_REGISTER -> applyCustomer(claimed, disposition, customerAttempt, nowEpochMs)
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
                OutboxOperationType.KITCHEN_ITEM_STATUS -> applyKitchenSideEffects(
                    claimed = claimed,
                    disposition = disposition,
                    kitchenItemDto = kitchenItemDto,
                    nowEpochMs = nowEpochMs,
                )
            }
            if (claimed.operationType == OutboxOperationType.KITCHEN_ITEM_STATUS &&
                (disposition is OutboxSendDisposition.Conflict ||
                    disposition is OutboxSendDisposition.FailedFinal)
            ) {
                blockDependentKitchenOps(
                    parentOperationId = claimed.operationId,
                    reason = "PARENT_${disposition.toOutboxStatus()}: ${
                        when (disposition) {
                            is OutboxSendDisposition.Conflict -> disposition.lastError
                            is OutboxSendDisposition.FailedFinal -> disposition.lastError
                            else -> "blocked"
                        }
                    }",
                    nowEpochMs = nowEpochMs,
                )
            }
        }
    }

    private suspend fun applyCustomer(
        claimed: OutboxOperationEntity,
        disposition: OutboxSendDisposition,
        attempt: OutboxHttpSender.HttpAttempt?,
        now: Long,
    ) {
        val dao = database.localCustomerDao()
        val row = dao.get(claimed.entityId) ?: throw LocalMirrorMissingException(claimed.entityId)
        val result = attempt?.customer
        val matchId = attempt?.matchId
        val updated = when {
            disposition is OutboxSendDisposition.Confirmed && result != null -> {
                val replacement = attempt.replacementQr
                val qrValid = result.status == "ACTIVE" && (result.qrValid || replacement != null)
                val qrPending = result.status == "ACTIVE" && !qrValid
                row.copy(
                    serverId = result.id, customerStatus = result.status,
                    phoneVerified = result.phoneVerified ?: row.phoneVerified,
                    emailVerified = result.emailVerified ?: row.emailVerified,
                    syncStatus = if (qrPending) CustomerSyncStatus.QR_PENDING.name else CustomerSyncStatus.SYNCED.name,
                    qrValid = qrValid, encryptedQr = replacement ?: row.encryptedQr,
                    lastSyncError = if (qrPending) "CUSTOMER_QR_PENDING" else null,
                )
            }
            disposition is OutboxSendDisposition.Confirmed && matchId != null -> row.copy(
                syncStatus = CustomerSyncStatus.MATCH_REQUIRED.name,
                matchRequestId = matchId, lastSyncError = "CUSTOMER_MATCH_REQUIRED",
            )
            disposition is OutboxSendDisposition.Conflict -> row.copy(
                syncStatus = CustomerSyncStatus.CONFLICT.name, qrValid = false, lastSyncError = disposition.lastError,
            )
            disposition is OutboxSendDisposition.FailedFinal -> row.copy(
                syncStatus = CustomerSyncStatus.FAILED.name, qrValid = false, lastSyncError = disposition.lastError,
            )
            disposition is OutboxSendDisposition.AuthBlocked -> row.copy(lastSyncError = disposition.lastError)
            disposition is OutboxSendDisposition.RetryWait -> row.copy(lastSyncError = disposition.lastError)
            disposition is OutboxSendDisposition.UnknownResult -> row.copy(lastSyncError = disposition.lastError)
            else -> throw LocalMirrorMissingException(claimed.entityId)
        }
        if (dao.update(updated.copy(updatedAtEpochMs = now)) != 1) throw LocalMirrorMissingException(claimed.entityId)
        if ((disposition is OutboxSendDisposition.Conflict || disposition is OutboxSendDisposition.FailedFinal) &&
            row.matchRequestId == null && row.serverId == null
        ) {
            for (dependent in outboxDao.getDependents(claimed.operationId)) {
                if (dependent.operationType != OutboxOperationType.ORDER_CREATE || dependent.status == OutboxStatus.CONFIRMED) continue
                val conflict = OutboxSendDisposition.Conflict("CUSTOMER_REGISTRATION_FAILED")
                writeOutboxState(dependent, conflict)
                applyCreateSideEffects(dependent, conflict, null, now)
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

    private suspend fun applyKitchenSideEffects(
        claimed: OutboxOperationEntity,
        disposition: OutboxSendDisposition,
        kitchenItemDto: KitchenItemDto?,
        nowEpochMs: Long,
    ) {
        when (disposition) {
            is OutboxSendDisposition.Confirmed -> {
                val dto = kitchenItemDto
                    ?: throw LocalMirrorMissingException("missing KitchenItemDto for status confirm")
                val cached = resolveKitchenCache(claimed, dto)
                    ?: throw LocalMirrorMissingException(claimed.entityId)
                val deviceStation = deviceDao.get()?.kitchenStationCode
                // Tip across LEGACY_ITEM + KITCHEN_TASK for THIS task (not claimed.entityId alone).
                val remainingDesired = taskOutboxLinker
                    .unfinishedOperationsForTask(
                        task = cached,
                        deviceStationCode = deviceStation,
                        excludingOperationId = claimed.operationId,
                    )
                    .maxByOrNull { it.createdAtEpochMs }
                    ?.let { kitchenPayloadFactory.fromJson(it.payload)?.status }
                val rows = kitchenItemDao.updateStatuses(
                    taskId = cached.taskId,
                    serverStatus = dto.status.uppercase(),
                    localDesiredStatus = remainingDesired,
                    updatedAtEpochMs = nowEpochMs,
                )
                if (rows != 1) throw LocalMirrorMissingException(cached.taskId)
                kitchenItemDao.upsert(
                    cached.copy(
                        orderItemId = dto.resolvedOrderItemId() ?: cached.orderItemId,
                        serverStatus = dto.status.uppercase(),
                        localDesiredStatus = remainingDesired,
                        productName = dto.productName,
                        quantity = dto.quantity,
                        comment = dto.comment,
                        orderNumber = dto.orderNumber,
                        stationCode = dto.kitchenStationCode?.takeIf { it.isNotBlank() }
                            ?: cached.stationCode,
                        updatedAtEpochMs = nowEpochMs,
                        cachedAtEpochMs = nowEpochMs,
                    ),
                )
            }
            is OutboxSendDisposition.Conflict,
            is OutboxSendDisposition.FailedFinal,
            -> {
                // Identity / status conflicts must keep CONFLICT|FAILED_FINAL in Outbox.
                // Missing/ambiguous local mirror must not downgrade them to UNKNOWN_RESULT.
                val cached = resolveKitchenCache(claimed, kitchenItemDto) ?: return
                kitchenItemDao.update(
                    cached.copy(updatedAtEpochMs = nowEpochMs),
                )
            }
            else -> Unit
        }
    }

    /**
     * Resolve local kitchen_task_cache row for a confirmed/conflicted outbox op.
     *
     * KITCHEN_TASK: entityId is taskId.
     * LEGACY_ITEM:
     * - explicit `task_id` → must resolve that row (no orderItemId+station fallback);
     * - no explicit `task_id` → unambiguous orderItemId+station (or single row) only.
     */
    private suspend fun resolveKitchenCache(
        claimed: OutboxOperationEntity,
        dto: KitchenItemDto?,
    ): KitchenItemEntity? {
        when (claimed.targetKind) {
            OutboxTargetKind.KITCHEN_TASK -> return kitchenItemDao.getById(claimed.entityId)
            OutboxTargetKind.LEGACY_ITEM -> {
                val explicitTaskId = dto?.explicitTaskId()
                if (explicitTaskId != null) {
                    val byTask = kitchenItemDao.getById(explicitTaskId) ?: return null
                    if (byTask.orderItemId.isNotBlank() &&
                        byTask.orderItemId != claimed.entityId
                    ) {
                        return null
                    }
                    val responseStation = dto.kitchenStationCode?.takeIf { it.isNotBlank() }
                    if (responseStation != null &&
                        byTask.stationCode.isNotBlank() &&
                        responseStation != byTask.stationCode
                    ) {
                        return null
                    }
                    return byTask
                }
                // No explicit task_id: do not treat dto.id as task identity for legacy.
                val station = dto?.kitchenStationCode?.takeIf { it.isNotBlank() }
                    ?: deviceDao.get()?.kitchenStationCode?.takeIf { it.isNotBlank() }
                if (station != null) {
                    kitchenItemDao.getByOrderItemIdAndStation(claimed.entityId, station)
                        ?.let { return it }
                    return null
                }
                val byItem = kitchenItemDao.getByOrderItemId(claimed.entityId)
                return byItem.singleOrNull()
            }
        }
    }

    /**
     * Parent kitchen CONFLICT / FAILED_FINAL blocks dependents — never send blindly.
     */
    private suspend fun blockDependentKitchenOps(
        parentOperationId: String,
        reason: String,
        nowEpochMs: Long,
    ) {
        val queue = ArrayDeque(outboxDao.getDependents(parentOperationId))
        while (queue.isNotEmpty()) {
            val dep = queue.removeFirst()
            if (dep.operationType != OutboxOperationType.KITCHEN_ITEM_STATUS) continue
            if (dep.status == OutboxStatus.CONFIRMED ||
                dep.status == OutboxStatus.CONFLICT ||
                dep.status == OutboxStatus.FAILED_FINAL
            ) {
                continue
            }
            outboxDao.updateState(
                operationId = dep.operationId,
                status = OutboxStatus.CONFLICT,
                retryCount = dep.retryCount,
                nextRetryAtEpochMs = null,
                lastError = reason,
                serverResult = null,
                claimedAtEpochMs = null,
                claimedBy = null,
                leaseUntilEpochMs = null,
            )
            queue.addAll(outboxDao.getDependents(dep.operationId))
        }
        // Touch cache timestamp for UI observers (task-scoped or legacy unique map).
        val parent = outboxDao.getById(parentOperationId) ?: return
        val cached = when (parent.targetKind) {
            OutboxTargetKind.KITCHEN_TASK -> kitchenItemDao.getById(parent.entityId)
            OutboxTargetKind.LEGACY_ITEM ->
                kitchenItemDao.getByOrderItemId(parent.entityId).singleOrNull()
        }
        cached?.let { kitchenItemDao.update(it.copy(updatedAtEpochMs = nowEpochMs)) }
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
