package ru.vkysno.app.core.sync

/**
 * Aggregate outcome of one [SyncEngine.flush] pass.
 */
data class SyncResult(
    val attempted: Int = 0,
    val confirmed: Int = 0,
    val retryScheduled: Int = 0,
    val conflicts: Int = 0,
    val failedFinal: Int = 0,
    val recoveredStale: Int = 0,
    val stoppedReason: StopReason? = null,
) {
    enum class StopReason {
        AuthFailure,
        QueueEmpty,
        Cancelled,
    }

    val hadWork: Boolean
        get() = attempted > 0 || recoveredStale > 0
}
