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
        WHERE status IN ('PENDING', 'RETRY_WAIT', 'UNKNOWN_RESULT')
          AND (nextRetryAtEpochMs IS NULL OR nextRetryAtEpochMs <= :nowEpochMs)
          AND (
            dependsOnOperationId IS NULL
            OR EXISTS (
              SELECT 1 FROM outbox_operation dep
              WHERE dep.operationId = outbox_operation.dependsOnOperationId
                AND dep.status = 'CONFIRMED'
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
                AND dep.status = 'CONFIRMED'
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
}
