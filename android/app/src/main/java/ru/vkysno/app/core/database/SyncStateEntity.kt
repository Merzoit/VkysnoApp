package ru.vkysno.app.core.database

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * Singleton sync metadata for this device. No secrets / tokens.
 * Pending outbox count is queried from [OutboxDao], not cached here.
 */
@Entity(tableName = "sync_state")
data class SyncStateEntity(
    @PrimaryKey val id: Int = SINGLETON_ID,
    val lastSuccessfulPushAtEpochMs: Long? = null,
    val lastSuccessfulPullAtEpochMs: Long? = null,
    val lastMenuSyncAtEpochMs: Long? = null,
    val lastKitchenSyncAtEpochMs: Long? = null,
    val syncEnabled: Boolean = true,
    val lastSyncError: String? = null,
) {
    companion object {
        const val SINGLETON_ID = 1
    }
}
