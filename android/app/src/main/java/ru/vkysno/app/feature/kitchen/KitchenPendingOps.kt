package ru.vkysno.app.feature.kitchen

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import ru.vkysno.app.domain.model.KitchenItem
import ru.vkysno.app.domain.model.KitchenItemStatus
import ru.vkysno.app.domain.model.PendingKitchenStatusOp
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

sealed class BeginStatusOpResult {
    data class Created(val op: PendingKitchenStatusOp) : BeginStatusOpResult()
    data class Reused(val op: PendingKitchenStatusOp) : BeginStatusOpResult()
    data class BlockedByPendingOperation(val op: PendingKitchenStatusOp) : BeginStatusOpResult()
    data class BlockedByIdempotencyConflict(val op: PendingKitchenStatusOp) : BeginStatusOpResult()
}

data class PendingReconcileResult(
    val clearedItemIds: List<String> = emptyList(),
    val ambiguousItemIds: List<String> = emptyList(),
)

/**
 * Legacy in-memory pending ops (kept for unit tests of begin/reuse semantics).
 * Production Kitchen Board uses durable Outbox via [KitchenUpdateItemStatusUseCase]
 * and [KitchenOutboxState] (stage 6.6).
 */
@Singleton
class KitchenPendingOps @Inject constructor() {
    private val ops = ConcurrentHashMap<String, PendingKitchenStatusOp>()
    private val _revision = MutableStateFlow(0)
    val revision: StateFlow<Int> = _revision.asStateFlow()

    fun beginOrReuse(
        itemId: String,
        targetStatus: KitchenItemStatus,
        baselineStatus: KitchenItemStatus,
    ): BeginStatusOpResult {
        val existing = ops[itemId]
        if (existing != null) {
            if (existing.idempotencyConflict) {
                return BeginStatusOpResult.BlockedByIdempotencyConflict(existing)
            }
            if (existing.unknownResult) {
                return if (existing.targetStatus == targetStatus) {
                    BeginStatusOpResult.Reused(existing)
                } else {
                    BeginStatusOpResult.BlockedByPendingOperation(existing)
                }
            }
            // Unfinished in-flight op: never replace with a different target / new UUID.
            return if (existing.targetStatus == targetStatus) {
                BeginStatusOpResult.Reused(existing)
            } else {
                BeginStatusOpResult.BlockedByPendingOperation(existing)
            }
        }
        val created = PendingKitchenStatusOp(
            itemId = itemId,
            targetStatus = targetStatus,
            operationId = UUID.randomUUID().toString(),
            baselineStatus = baselineStatus,
        )
        ops[itemId] = created
        bump()
        return BeginStatusOpResult.Created(created)
    }

    fun get(itemId: String): PendingKitchenStatusOp? = ops[itemId]

    fun snapshot(): Map<String, PendingKitchenStatusOp> = ops.toMap()

    fun markUnknown(itemId: String) {
        ops.computeIfPresent(itemId) { _, op ->
            op.copy(unknownResult = true, idempotencyConflict = false)
        }
        bump()
    }

    fun markIdempotencyConflict(itemId: String) {
        ops.computeIfPresent(itemId) { _, op ->
            op.copy(idempotencyConflict = true, unknownResult = false)
        }
        bump()
    }

    fun clear(itemId: String) {
        if (ops.remove(itemId) != null) bump()
    }

    fun clearAll() {
        if (ops.isNotEmpty()) {
            ops.clear()
            bump()
        }
    }

    /**
     * Reconcile only ops whose REST outcome is already classified as unknown.
     * In-flight ops (unknownResult=false) must not be cleared by a concurrent snapshot,
     * otherwise a later Network/Timeout cannot retry with the same operation_id.
     * Idempotency-conflict ops are never auto-cleared.
     *
     * For unknown ops:
     * - status == target → confirmed, clear
     * - status == baseline → not applied yet, keep for identical retry
     * - otherwise → ambiguous, keep pending and report
     */
    fun reconcileWithItems(items: Collection<KitchenItem>): PendingReconcileResult {
        if (ops.isEmpty()) return PendingReconcileResult()
        val byId = items.associateBy { it.id }
        val cleared = mutableListOf<String>()
        val ambiguous = mutableListOf<String>()
        for ((itemId, op) in ops.toMap()) {
            if (op.idempotencyConflict) continue
            if (!op.unknownResult) continue
            val item = byId[itemId] ?: continue
            when {
                item.status == op.targetStatus -> {
                    ops.remove(itemId)
                    cleared += itemId
                }
                item.status == op.baselineStatus -> {
                    // Still waiting / not applied — keep for retry.
                }
                else -> {
                    ambiguous += itemId
                }
            }
        }
        if (cleared.isNotEmpty()) bump()
        return PendingReconcileResult(clearedItemIds = cleared, ambiguousItemIds = ambiguous)
    }

    private fun bump() {
        _revision.update { it + 1 }
    }
}
