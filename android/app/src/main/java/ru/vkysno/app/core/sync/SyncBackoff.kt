package ru.vkysno.app.core.sync

/**
 * Deterministic exponential backoff for outbox retries.
 * retryCount=1 → 2s, 2 → 4s, 3 → 8s, … capped at [MAX_DELAY_MS].
 */
object SyncBackoff {
    const val MAX_DELAY_MS: Long = 5 * 60 * 1000L
    private const val BASE_DELAY_MS: Long = 2_000L

    fun delayMsAfterFailure(retryCount: Int): Long {
        val cappedExponent = (retryCount - 1).coerceIn(0, 16)
        val raw = BASE_DELAY_MS * (1L shl cappedExponent)
        return raw.coerceAtMost(MAX_DELAY_MS)
    }

    fun nextRetryAtEpochMs(
        nowEpochMs: Long,
        retryCount: Int,
        retryAfterSeconds: Long? = null,
    ): Long {
        if (retryAfterSeconds != null && retryAfterSeconds >= 0L) {
            return nowEpochMs + retryAfterSeconds * 1_000L
        }
        return nowEpochMs + delayMsAfterFailure(retryCount)
    }
}
