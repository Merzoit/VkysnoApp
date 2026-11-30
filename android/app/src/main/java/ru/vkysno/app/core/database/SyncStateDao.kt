package ru.vkysno.app.core.database

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

@Dao
interface SyncStateDao {

    @Query("SELECT * FROM sync_state WHERE id = :id LIMIT 1")
    suspend fun get(id: Int = SyncStateEntity.SINGLETON_ID): SyncStateEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(state: SyncStateEntity)

    @Query(
        """
        UPDATE sync_state
        SET lastSuccessfulPushAtEpochMs = :atEpochMs
        WHERE id = :id
        """,
    )
    suspend fun setLastSuccessfulPush(
        atEpochMs: Long,
        id: Int = SyncStateEntity.SINGLETON_ID,
    ): Int

    @Query(
        """
        UPDATE sync_state
        SET lastSuccessfulPullAtEpochMs = :atEpochMs
        WHERE id = :id
        """,
    )
    suspend fun setLastSuccessfulPull(
        atEpochMs: Long,
        id: Int = SyncStateEntity.SINGLETON_ID,
    ): Int

    @Query(
        """
        UPDATE sync_state
        SET lastMenuSyncAtEpochMs = :atEpochMs
        WHERE id = :id
        """,
    )
    suspend fun setLastMenuSync(
        atEpochMs: Long,
        id: Int = SyncStateEntity.SINGLETON_ID,
    ): Int

    @Query(
        """
        UPDATE sync_state
        SET lastKitchenSyncAtEpochMs = :atEpochMs
        WHERE id = :id
        """,
    )
    suspend fun setLastKitchenSync(
        atEpochMs: Long,
        id: Int = SyncStateEntity.SINGLETON_ID,
    ): Int

    @Query(
        """
        UPDATE sync_state
        SET lastSyncError = :error
        WHERE id = :id
        """,
    )
    suspend fun setLastSyncError(
        error: String?,
        id: Int = SyncStateEntity.SINGLETON_ID,
    ): Int
}
