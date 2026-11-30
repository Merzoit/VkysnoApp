package ru.vkysno.app.core.work

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import ru.vkysno.app.core.database.OutboxDao
import javax.inject.Inject
import javax.inject.Singleton

/** Testable facade over [SyncScheduler]. */
interface SyncCoordinator {
    /** After Room commit that inserted/updated reclaimable Outbox rows. */
    fun requestSyncAfterEnqueue()

    /**
     * Cold start / process recreate: schedule only if unfinished reclaimable ops exist.
     */
    fun ensurePendingSyncOnAppStart()
}

@Singleton
class AndroidSyncCoordinator @Inject constructor(
    @ApplicationContext private val context: Context,
    private val outboxDao: OutboxDao,
) : SyncCoordinator {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun requestSyncAfterEnqueue() {
        SyncScheduler.requestSync(context)
    }

    override fun ensurePendingSyncOnAppStart() {
        scope.launch {
            val pending = outboxDao.countPendingOperations()
            if (pending > 0) {
                SyncScheduler.requestSync(context)
            }
        }
    }
}
