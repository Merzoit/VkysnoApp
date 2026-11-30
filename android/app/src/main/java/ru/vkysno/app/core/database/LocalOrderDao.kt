package ru.vkysno.app.core.database

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
abstract class LocalOrderDao {

    @Query("SELECT * FROM local_order WHERE orderUuid = :orderUuid LIMIT 1")
    abstract suspend fun getOrder(orderUuid: String): LocalOrderEntity?

    @Query("SELECT * FROM local_order WHERE orderUuid = :orderUuid LIMIT 1")
    abstract fun observeOrder(orderUuid: String): Flow<LocalOrderEntity?>

    @Query(
        """
        SELECT * FROM local_order_item
        WHERE orderUuid = :orderUuid
        ORDER BY productNameSnapshot ASC
        """,
    )
    abstract suspend fun getItems(orderUuid: String): List<LocalOrderItemEntity>

    @Query(
        """
        SELECT * FROM local_order
        WHERE syncStatus = :status
        ORDER BY updatedAtEpochMs DESC
        """,
    )
    abstract suspend fun getOrdersBySyncStatus(status: LocalOrderSyncStatus): List<LocalOrderEntity>

    /**
     * Unfinished operator checkouts: not yet paid, or create still pending/conflict.
     */
    @Query(
        """
        SELECT * FROM local_order
        WHERE paymentStatus != 'PAID'
           OR syncStatus IN ('PENDING_SYNC', 'CONFLICT', 'DRAFT')
        ORDER BY updatedAtEpochMs DESC
        """,
    )
    abstract suspend fun getUnfinishedOrders(): List<LocalOrderEntity>

    @Query(
        """
        SELECT * FROM local_order
        WHERE paymentStatus != 'PAID'
           OR syncStatus IN ('PENDING_SYNC', 'CONFLICT', 'DRAFT')
        ORDER BY updatedAtEpochMs DESC
        """,
    )
    abstract fun observeUnfinishedOrders(): Flow<List<LocalOrderEntity>>

    @Query("SELECT * FROM local_order ORDER BY updatedAtEpochMs DESC")
    abstract suspend fun getAllOrders(): List<LocalOrderEntity>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    abstract suspend fun insertOrder(order: LocalOrderEntity)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    abstract suspend fun insertItems(items: List<LocalOrderItemEntity>)

    @Update
    abstract suspend fun updateOrder(order: LocalOrderEntity)

    @Query(
        """
        UPDATE local_order
        SET syncStatus = :status, updatedAtEpochMs = :updatedAtEpochMs
        WHERE orderUuid = :orderUuid
        """,
    )
    abstract suspend fun updateSyncStatus(
        orderUuid: String,
        status: LocalOrderSyncStatus,
        updatedAtEpochMs: Long,
    ): Int

    @Query(
        """
        UPDATE local_order
        SET serverNumber = :serverNumber,
            serverTotalKopecks = :serverTotalKopecks,
            syncStatus = :syncStatus,
            updatedAtEpochMs = :updatedAtEpochMs
        WHERE orderUuid = :orderUuid
        """,
    )
    abstract suspend fun updateServerAck(
        orderUuid: String,
        serverNumber: Long,
        serverTotalKopecks: Long,
        syncStatus: LocalOrderSyncStatus,
        updatedAtEpochMs: Long,
    ): Int

    @Query(
        """
        UPDATE local_order
        SET paymentStatus = :paymentStatus,
            serverNumber = CASE WHEN :serverNumber IS NULL THEN serverNumber ELSE :serverNumber END,
            serverTotalKopecks = CASE WHEN :serverTotalKopecks IS NULL THEN serverTotalKopecks ELSE :serverTotalKopecks END,
            updatedAtEpochMs = :updatedAtEpochMs
        WHERE orderUuid = :orderUuid
        """,
    )
    abstract suspend fun updatePaymentMirror(
        orderUuid: String,
        paymentStatus: String,
        serverNumber: Long?,
        serverTotalKopecks: Long?,
        updatedAtEpochMs: Long,
    ): Int

    @Transaction
    open suspend fun insertOrderWithItems(
        order: LocalOrderEntity,
        items: List<LocalOrderItemEntity>,
    ) {
        insertOrder(order)
        if (items.isNotEmpty()) {
            insertItems(items)
        }
    }

    @Transaction
    open suspend fun getOrderWithItems(orderUuid: String): Pair<LocalOrderEntity, List<LocalOrderItemEntity>>? {
        val order = getOrder(orderUuid) ?: return null
        return order to getItems(orderUuid)
    }
}
