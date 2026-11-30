package ru.vkysno.app.core.sync

/** Injectable clock for SyncEngine backoff / lease / recovery tests. */
fun interface SyncClock {
    fun nowEpochMs(): Long
}

object SystemSyncClock : SyncClock {
    override fun nowEpochMs(): Long = System.currentTimeMillis()
}
