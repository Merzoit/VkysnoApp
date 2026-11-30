package ru.vkysno.app.core.sync

import org.junit.Assert.assertEquals
import org.junit.Test

class SyncBackoffTest {

    @Test
    fun exponentialDelaysAndCap() {
        assertEquals(2_000L, SyncBackoff.delayMsAfterFailure(1))
        assertEquals(4_000L, SyncBackoff.delayMsAfterFailure(2))
        assertEquals(8_000L, SyncBackoff.delayMsAfterFailure(3))
        assertEquals(16_000L, SyncBackoff.delayMsAfterFailure(4))
        assertEquals(SyncBackoff.MAX_DELAY_MS, SyncBackoff.delayMsAfterFailure(20))
    }

    @Test
    fun nextRetryUsesNowNotCreatedAt() {
        val now = 1_000_000L
        assertEquals(now + 2_000L, SyncBackoff.nextRetryAtEpochMs(now, 1))
        assertEquals(now + 30_000L, SyncBackoff.nextRetryAtEpochMs(now, 1, retryAfterSeconds = 30))
    }
}
