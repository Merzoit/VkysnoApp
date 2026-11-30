package ru.vkysno.app.core.work

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncFollowUpPlannerTest {

    @Test
    fun emptyPending_noFollowUp() {
        val d = SyncFollowUpPlanner.decide(
            nowEpochMs = 1_000L,
            pendingCount = 0,
            readyCount = 0,
            earliestNextRetryAtEpochMs = 5_000L,
            earliestActiveLeaseUntilEpochMs = 4_000L,
            stoppedForAuthFailure = false,
        )
        assertEquals(SyncFollowUpPlanner.Decision.None, d)
    }

    @Test
    fun readyOps_immediate() {
        val d = SyncFollowUpPlanner.decide(
            nowEpochMs = 1_000L,
            pendingCount = 2,
            readyCount = 1,
            earliestNextRetryAtEpochMs = null,
            earliestActiveLeaseUntilEpochMs = null,
            stoppedForAuthFailure = false,
        )
        assertEquals(SyncFollowUpPlanner.Decision.Immediate, d)
    }

    @Test
    fun authFailure_noFollowUpEvenIfPending() {
        val d = SyncFollowUpPlanner.decide(
            nowEpochMs = 1_000L,
            pendingCount = 1,
            readyCount = 1,
            earliestNextRetryAtEpochMs = null,
            earliestActiveLeaseUntilEpochMs = null,
            stoppedForAuthFailure = true,
        )
        assertEquals(SyncFollowUpPlanner.Decision.None, d)
    }

    @Test
    fun inProgress_futureLease_schedulesDelayed() {
        val d = SyncFollowUpPlanner.decide(
            nowEpochMs = 1_000L,
            pendingCount = 1,
            readyCount = 0,
            earliestNextRetryAtEpochMs = null,
            earliestActiveLeaseUntilEpochMs = 1_000L + 45_000L,
            stoppedForAuthFailure = false,
        )
        assertTrue(d is SyncFollowUpPlanner.Decision.Delayed)
        assertEquals(45_000L, (d as SyncFollowUpPlanner.Decision.Delayed).delayMs)
    }

    @Test
    fun retryWait_futureBackoff_schedulesDelayed() {
        val d = SyncFollowUpPlanner.decide(
            nowEpochMs = 10_000L,
            pendingCount = 1,
            readyCount = 0,
            earliestNextRetryAtEpochMs = 10_000L + 8_000L,
            earliestActiveLeaseUntilEpochMs = null,
            stoppedForAuthFailure = false,
        )
        assertEquals(8_000L, (d as SyncFollowUpPlanner.Decision.Delayed).delayMs)
    }

    @Test
    fun inProgressPlusRetryWait_picksNearestContinuation() {
        val now = 100_000L
        val leaseAt = now + 50_000L
        val retryAt = now + 12_000L
        val next = SyncFollowUpPlanner.earliestContinuationEpochMs(
            nowEpochMs = now,
            earliestNextRetryAtEpochMs = retryAt,
            earliestActiveLeaseUntilEpochMs = leaseAt,
        )
        assertEquals(retryAt, next)

        val d = SyncFollowUpPlanner.decide(
            nowEpochMs = now,
            pendingCount = 2,
            readyCount = 0,
            earliestNextRetryAtEpochMs = retryAt,
            earliestActiveLeaseUntilEpochMs = leaseAt,
            stoppedForAuthFailure = false,
        )
        assertEquals(12_000L, (d as SyncFollowUpPlanner.Decision.Delayed).delayMs)
    }

    @Test
    fun severalLeases_plannerUsesEarliestProvided() {
        // DAO returns MIN(lease); planner trusts that single earliest value.
        val now = 1_000L
        val earliestLease = now + 5_000L
        val d = SyncFollowUpPlanner.decide(
            nowEpochMs = now,
            pendingCount = 3,
            readyCount = 0,
            earliestNextRetryAtEpochMs = null,
            earliestActiveLeaseUntilEpochMs = earliestLease,
            stoppedForAuthFailure = false,
        )
        assertEquals(5_000L, (d as SyncFollowUpPlanner.Decision.Delayed).delayMs)
    }

    @Test
    fun pastTimestamps_ignored() {
        val d = SyncFollowUpPlanner.decide(
            nowEpochMs = 10_000L,
            pendingCount = 1,
            readyCount = 0,
            earliestNextRetryAtEpochMs = 9_000L,
            earliestActiveLeaseUntilEpochMs = 8_000L,
            stoppedForAuthFailure = false,
        )
        assertEquals(SyncFollowUpPlanner.Decision.None, d)
    }

    @Test
    fun leaseEqualNow_notScheduledAsActive_daoWouldReturnNull() {
        // DAO getEarliestActiveLeaseUntilEpochMs uses leaseUntil > now, so == now → null.
        // Recover uses <= now; Worker flush at expiry recovers without busy-loop delay.
        val d = SyncFollowUpPlanner.decide(
            nowEpochMs = 10_000L,
            pendingCount = 1,
            readyCount = 0,
            earliestNextRetryAtEpochMs = null,
            earliestActiveLeaseUntilEpochMs = null,
            stoppedForAuthFailure = false,
        )
        assertEquals(SyncFollowUpPlanner.Decision.None, d)
    }
}
