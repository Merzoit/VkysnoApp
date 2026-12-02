package ru.vkysno.app.core.database

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction

@Dao
abstract class OutboxDao {

    @Insert(onConflict = OnConflictStrategy.ABORT)
    abstract suspend fun insert(operation: OutboxOperationEntity)

    @Query("SELECT * FROM outbox_operation WHERE operationId = :operationId LIMIT 1")
    abstract suspend fun getById(operationId: String): OutboxOperationEntity?

    @Query(
        """
        SELECT * FROM outbox_operation
        WHERE status IN (:statuses)
        ORDER BY createdAtEpochMs ASC
        """,
    )
    abstract suspend fun getByStatuses(statuses: List<OutboxStatus>): List<OutboxOperationEntity>

    @Query(
        """
        SELECT * FROM outbox_operation
        WHERE entityId = :entityId
        ORDER BY createdAtEpochMs ASC
        """,
    )
    abstract suspend fun getByEntityId(entityId: String): List<OutboxOperationEntity>

    @Query(
        """
        SELECT * FROM outbox_operation
        WHERE dependsOnOperationId = :operationId
        ORDER BY createdAtEpochMs ASC
        """,
    )
    abstract suspend fun getDependents(operationId: String): List<OutboxOperationEntity>

    @Query(
        """
        SELECT * FROM outbox_operation
        WHERE status IN ('PENDING', 'RETRY_WAIT', 'UNKNOWN_RESULT')
          AND (nextRetryAtEpochMs IS NULL OR nextRetryAtEpochMs <= :nowEpochMs)
          AND (
            dependsOnOperationId IS NULL
            OR EXISTS (
              SELECT 1 FROM outbox_operation dep
              WHERE dep.operationId = outbox_operation.dependsOnOperationId
                AND (dep.status = 'CONFIRMED' OR (
                    outbox_operation.operationType = 'ORDER_CREATE' AND dep.operationType = 'CUSTOMER_REGISTER'
                    AND EXISTS (SELECT 1 FROM local_customer c WHERE c.operationId = dep.operationId
                        AND (c.matchRequestId IS NOT NULL OR c.serverId IS NOT NULL))
                ))
            )
          )
        ORDER BY createdAtEpochMs ASC
        """,
    )
    abstract suspend fun getReadyToSend(nowEpochMs: Long): List<OutboxOperationEntity>

    @Query(
        """
        SELECT COUNT(*) FROM outbox_operation
        WHERE status IN ('PENDING', 'IN_PROGRESS', 'RETRY_WAIT', 'UNKNOWN_RESULT')
        """,
    )
    abstract suspend fun countPendingOperations(): Int

    /**
     * Earliest future backoff timestamp among reclaimable ops.
     * Used by SyncWorker to schedule delayed WorkManager without busy polling.
     */
    @Query(
        """
        SELECT MIN(nextRetryAtEpochMs) FROM outbox_operation
        WHERE status IN ('PENDING', 'RETRY_WAIT', 'UNKNOWN_RESULT')
          AND nextRetryAtEpochMs IS NOT NULL
          AND nextRetryAtEpochMs > :nowEpochMs
        """,
    )
    abstract suspend fun getEarliestNextRetryAtEpochMs(nowEpochMs: Long): Long?

    /**
     * Earliest still-active lease among IN_PROGRESS ops.
     * After process death, SyncWorker schedules delayed work until this time so
     * [recoverStaleInProgress] can reclaim the row on the next flush.
     */
    @Query(
        """
        SELECT MIN(leaseUntilEpochMs) FROM outbox_operation
        WHERE status = 'IN_PROGRESS'
          AND leaseUntilEpochMs IS NOT NULL
          AND leaseUntilEpochMs > :nowEpochMs
        """,
    )
    abstract suspend fun getEarliestActiveLeaseUntilEpochMs(nowEpochMs: Long): Long?

    /**
     * Conditional atomic claim. Returns rows affected (1 = success, 0 = not claimed).
     * Does not mutate payload / payloadHash / operationId.
     */
    @Query(
        """
        UPDATE outbox_operation
        SET status = 'IN_PROGRESS',
            claimedAtEpochMs = :claimedAtEpochMs,
            claimedBy = :claimedBy,
            leaseUntilEpochMs = :leaseUntilEpochMs,
            lastError = NULL
        WHERE operationId = :operationId
          AND status IN ('PENDING', 'RETRY_WAIT', 'UNKNOWN_RESULT')
          AND (nextRetryAtEpochMs IS NULL OR nextRetryAtEpochMs <= :nowEpochMs)
          AND (
            dependsOnOperationId IS NULL
            OR EXISTS (
              SELECT 1 FROM outbox_operation dep
              WHERE dep.operationId = outbox_operation.dependsOnOperationId
                AND (dep.status = 'CONFIRMED' OR (
                    outbox_operation.operationType = 'ORDER_CREATE' AND dep.operationType = 'CUSTOMER_REGISTER'
                    AND EXISTS (SELECT 1 FROM local_customer c WHERE c.operationId = dep.operationId
                        AND (c.matchRequestId IS NOT NULL OR c.serverId IS NOT NULL))
                ))
            )
          )
        """,
    )
    abstract suspend fun claimOperation(
        operationId: String,
        nowEpochMs: Long,
        claimedAtEpochMs: Long,
        claimedBy: String,
        leaseUntilEpochMs: Long,
    ): Int

    @Transaction
    open suspend fun tryClaim(
        operationId: String,
        nowEpochMs: Long,
        claimedBy: String,
        leaseUntilEpochMs: Long,
    ): OutboxOperationEntity? {
        val rows = claimOperation(
            operationId = operationId,
            nowEpochMs = nowEpochMs,
            claimedAtEpochMs = nowEpochMs,
            claimedBy = claimedBy,
            leaseUntilEpochMs = leaseUntilEpochMs,
        )
        return if (rows == 1) getById(operationId) else null
    }

    @Query(
        """
        UPDATE outbox_operation
        SET status = :status,
            retryCount = :retryCount,
            nextRetryAtEpochMs = :nextRetryAtEpochMs,
            lastError = :lastError,
            serverResult = :serverResult,
            claimedAtEpochMs = :claimedAtEpochMs,
            claimedBy = :claimedBy,
            leaseUntilEpochMs = :leaseUntilEpochMs
        WHERE operationId = :operationId
        """,
    )
    abstract suspend fun updateState(
        operationId: String,
        status: OutboxStatus,
        retryCount: Int,
        nextRetryAtEpochMs: Long?,
        lastError: String?,
        serverResult: String?,
        claimedAtEpochMs: Long?,
        claimedBy: String?,
        leaseUntilEpochMs: Long?,
    ): Int

    @Query(
        """
        SELECT * FROM outbox_operation
        WHERE status = 'IN_PROGRESS'
          AND leaseUntilEpochMs IS NOT NULL
          AND leaseUntilEpochMs <= :nowEpochMs
        ORDER BY createdAtEpochMs ASC
        """,
    )
    abstract suspend fun getStaleInProgress(nowEpochMs: Long): List<OutboxOperationEntity>

    /**
     * Cold-start / lease recovery. Does not touch operationId, payload, or payloadHash.
     * Must only run under SyncEngine process-wide mutex.
     *
     * Boundary: leaseUntil <= now is expired; leaseUntil > now remains active
     * (matches [getEarliestActiveLeaseUntilEpochMs] which uses strict >).
     */
    @Query(
        """
        UPDATE outbox_operation
        SET status = 'UNKNOWN_RESULT',
            claimedAtEpochMs = NULL,
            claimedBy = NULL,
            leaseUntilEpochMs = NULL,
            lastError = :lastError
        WHERE status = 'IN_PROGRESS'
          AND leaseUntilEpochMs IS NOT NULL
          AND leaseUntilEpochMs <= :nowEpochMs
        """,
    )
    abstract suspend fun recoverStaleInProgress(
        nowEpochMs: Long,
        lastError: String = "lease_expired_recovery",
    ): Int

    @Query("""
        UPDATE outbox_operation SET status = 'PENDING', nextRetryAtEpochMs = NULL
        WHERE operationId = :operationId AND operationType = 'CUSTOMER_REGISTER' AND status = 'CONFIRMED'
    """)
    abstract suspend fun requeueCustomer(operationId: String): Int
}
