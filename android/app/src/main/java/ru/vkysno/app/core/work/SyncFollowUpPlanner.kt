package ru.vkysno.app.core.work

/**
 * Decides WorkManager follow-up after a SyncEngine.flush() without busy-looping.
 *
 * Considers ready ops, future [nextRetryAt], and active IN_PROGRESS leases so
 * process death during a lease can resume after expiry → recoverStaleInProgress.
 */
object SyncFollowUpPlanner {

    sealed class Decision {
        data object None : Decision()
        data object Immediate : Decision()
        data class Delayed(val delayMs: Long) : Decision()
    }

    fun decide(
        nowEpochMs: Long,
        pendingCount: Int,
        readyCount: Int,
        earliestNextRetryAtEpochMs: Long?,
        earliestActiveLeaseUntilEpochMs: Long?,
        stoppedForAuthFailure: Boolean,
    ): Decision {
        if (stoppedForAuthFailure || pendingCount <= 0) {
            return Decision.None
        }
        if (readyCount > 0) {
            return Decision.Immediate
        }
        val nextEventAt = earliestContinuationEpochMs(
            nowEpochMs = nowEpochMs,
            earliestNextRetryAtEpochMs = earliestNextRetryAtEpochMs,
            earliestActiveLeaseUntilEpochMs = earliestActiveLeaseUntilEpochMs,
        ) ?: return Decision.None
        return Decision.Delayed((nextEventAt - nowEpochMs).coerceAtLeast(1L))
    }

    /**
     * Nearest future moment that can unblock progress: backoff retry or lease expiry.
     */
    fun earliestContinuationEpochMs(
        nowEpochMs: Long,
        earliestNextRetryAtEpochMs: Long?,
        earliestActiveLeaseUntilEpochMs: Long?,
    ): Long? {
        val candidates = buildList {
            earliestNextRetryAtEpochMs?.takeIf { it > nowEpochMs }?.let { add(it) }
            earliestActiveLeaseUntilEpochMs?.takeIf { it > nowEpochMs }?.let { add(it) }
        }
        return candidates.minOrNull()
    }
}
