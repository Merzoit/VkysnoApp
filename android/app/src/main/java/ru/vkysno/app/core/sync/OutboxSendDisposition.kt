package ru.vkysno.app.core.sync

import ru.vkysno.app.core.database.OutboxStatus

/**
 * How SyncEngine should persist an Outbox row after one HTTP attempt.
 * Does not mutate operationId / payload / payloadHash.
 */
sealed class OutboxSendDisposition {
    data class Confirmed(
        val serverResultJson: String,
    ) : OutboxSendDisposition()

    data class RetryWait(
        val retryCount: Int,
        val nextRetryAtEpochMs: Long,
        val lastError: String,
    ) : OutboxSendDisposition()

    data class UnknownResult(
        val retryCount: Int,
        val nextRetryAtEpochMs: Long,
        val lastError: String,
    ) : OutboxSendDisposition()

    data class Conflict(
        val lastError: String,
        val serverResultJson: String? = null,
    ) : OutboxSendDisposition()

    data class FailedFinal(
        val lastError: String,
    ) : OutboxSendDisposition()

    /** Auth failure: keep reclaimable, stop flush. */
    data class AuthBlocked(
        val retryCount: Int,
        val nextRetryAtEpochMs: Long,
        val lastError: String,
    ) : OutboxSendDisposition()

    fun toOutboxStatus(): OutboxStatus = when (this) {
        is Confirmed -> OutboxStatus.CONFIRMED
        is RetryWait -> OutboxStatus.RETRY_WAIT
        is UnknownResult -> OutboxStatus.UNKNOWN_RESULT
        is Conflict -> OutboxStatus.CONFLICT
        is FailedFinal -> OutboxStatus.FAILED_FINAL
        is AuthBlocked -> OutboxStatus.RETRY_WAIT
    }

    val stopFlush: Boolean
        get() = this is AuthBlocked
}
