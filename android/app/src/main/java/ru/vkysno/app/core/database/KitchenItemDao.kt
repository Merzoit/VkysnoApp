package ru.vkysno.app.core.database

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
abstract class KitchenItemDao {

    @Query("SELECT * FROM kitchen_task_cache WHERE taskId = :taskId LIMIT 1")
    abstract suspend fun getById(taskId: String): KitchenItemEntity?

    @Query("SELECT * FROM kitchen_task_cache WHERE taskId = :taskId LIMIT 1")
    abstract fun observeById(taskId: String): Flow<KitchenItemEntity?>

    @Query(
        """
        SELECT * FROM kitchen_task_cache
        WHERE orderItemId = :orderItemId
        ORDER BY createdAt ASC, taskId ASC
        """,
    )
    abstract suspend fun getByOrderItemId(orderItemId: String): List<KitchenItemEntity>

    @Query(
        """
        SELECT * FROM kitchen_task_cache
        WHERE orderItemId = :orderItemId AND stationCode = :stationCode
        LIMIT 1
        """,
    )
    abstract suspend fun getByOrderItemIdAndStation(
        orderItemId: String,
        stationCode: String,
    ): KitchenItemEntity?

    @Query(
        """
        SELECT * FROM kitchen_task_cache
        WHERE stationCode = :stationCode
        ORDER BY createdAt ASC, taskId ASC
        """,
    )
    abstract suspend fun getByStation(stationCode: String): List<KitchenItemEntity>

    @Query(
        """
        SELECT * FROM kitchen_task_cache
        WHERE stationCode = :stationCode
        ORDER BY createdAt ASC, taskId ASC
        """,
    )
    abstract fun observeByStation(stationCode: String): Flow<List<KitchenItemEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun upsert(item: KitchenItemEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun upsertAll(items: List<KitchenItemEntity>)

    @Update
    abstract suspend fun update(item: KitchenItemEntity)

    @Query(
        """
        UPDATE kitchen_task_cache
        SET serverStatus = :serverStatus,
            localDesiredStatus = :localDesiredStatus,
            updatedAtEpochMs = :updatedAtEpochMs
        WHERE taskId = :taskId
        """,
    )
    abstract suspend fun updateStatuses(
        taskId: String,
        serverStatus: String,
        localDesiredStatus: String?,
        updatedAtEpochMs: Long,
    ): Int

    @Query(
        """
        UPDATE kitchen_task_cache
        SET localDesiredStatus = :localDesiredStatus,
            updatedAtEpochMs = :updatedAtEpochMs
        WHERE taskId = :taskId
        """,
    )
    abstract suspend fun updateLocalDesired(
        taskId: String,
        localDesiredStatus: String?,
        updatedAtEpochMs: Long,
    ): Int

    @Query("DELETE FROM kitchen_task_cache WHERE taskId = :taskId")
    abstract suspend fun delete(taskId: String): Int

    @Query(
        """
        DELETE FROM kitchen_task_cache
        WHERE stationCode = :stationCode
          AND taskId NOT IN (:keepTaskIds)
        """,
    )
    abstract suspend fun deleteStationTasksNotIn(
        stationCode: String,
        keepTaskIds: List<String>,
    ): Int

    @Transaction
    open suspend fun upsertBoardSnapshot(
        stationCode: String,
        items: List<KitchenItemEntity>,
        preserveLocalDesired: Map<String, String?>,
    ) {
        for (item in items) {
            val desired = preserveLocalDesired[item.taskId]
            upsert(
                if (desired != null) {
                    item.copy(localDesiredStatus = desired)
                } else {
                    item
                },
            )
        }
    }
}
