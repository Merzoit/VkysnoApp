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

    @Query("SELECT * FROM kitchen_item_cache WHERE itemId = :itemId LIMIT 1")
    abstract suspend fun getById(itemId: String): KitchenItemEntity?

    @Query("SELECT * FROM kitchen_item_cache WHERE itemId = :itemId LIMIT 1")
    abstract fun observeById(itemId: String): Flow<KitchenItemEntity?>

    @Query(
        """
        SELECT * FROM kitchen_item_cache
        WHERE stationCode = :stationCode
        ORDER BY createdAt ASC, itemId ASC
        """,
    )
    abstract suspend fun getByStation(stationCode: String): List<KitchenItemEntity>

    @Query(
        """
        SELECT * FROM kitchen_item_cache
        WHERE stationCode = :stationCode
        ORDER BY createdAt ASC, itemId ASC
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
        UPDATE kitchen_item_cache
        SET serverStatus = :serverStatus,
            localDesiredStatus = :localDesiredStatus,
            updatedAtEpochMs = :updatedAtEpochMs
        WHERE itemId = :itemId
        """,
    )
    abstract suspend fun updateStatuses(
        itemId: String,
        serverStatus: String,
        localDesiredStatus: String?,
        updatedAtEpochMs: Long,
    ): Int

    @Query(
        """
        UPDATE kitchen_item_cache
        SET localDesiredStatus = :localDesiredStatus,
            updatedAtEpochMs = :updatedAtEpochMs
        WHERE itemId = :itemId
        """,
    )
    abstract suspend fun updateLocalDesired(
        itemId: String,
        localDesiredStatus: String?,
        updatedAtEpochMs: Long,
    ): Int

    @Query("DELETE FROM kitchen_item_cache WHERE itemId = :itemId")
    abstract suspend fun delete(itemId: String): Int

    @Transaction
    open suspend fun upsertBoardSnapshot(
        stationCode: String,
        items: List<KitchenItemEntity>,
        preserveLocalDesired: Map<String, String?>,
    ) {
        for (item in items) {
            val desired = preserveLocalDesired[item.itemId]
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
