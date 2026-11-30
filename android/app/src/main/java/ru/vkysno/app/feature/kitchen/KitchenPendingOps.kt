package ru.vkysno.app.feature.kitchen

import ru.vkysno.app.domain.model.KitchenItemStatus
import ru.vkysno.app.domain.model.PendingKitchenStatusOp
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * In-memory pending kitchen status operations for identical retries.
 * Not persisted (offline sync is out of scope).
 */
@Singleton
class KitchenPendingOps @Inject constructor() {
    private val ops = ConcurrentHashMap<String, PendingKitchenStatusOp>()

    fun beginOrReuse(itemId: String, targetStatus: KitchenItemStatus): PendingKitchenStatusOp {
        val existing = ops[itemId]
        if (existing != null &&
            existing.targetStatus == targetStatus &&
            (existing.unknownResult || existing.idempotencyConflict)
        ) {
            return existing
        }
        if (existing != null && existing.targetStatus == targetStatus && !existing.unknownResult) {
            // In-flight same target — reuse id (double-tap guard in VM also applies).
            return existing
        }
        val created = PendingKitchenStatusOp(
            itemId = itemId,
            targetStatus = targetStatus,
            operationId = UUID.randomUUID().toString(),
        )
        ops[itemId] = created
        return created
    }

    fun get(itemId: String): PendingKitchenStatusOp? = ops[itemId]

    fun markUnknown(itemId: String) {
        ops.computeIfPresent(itemId) { _, op -> op.copy(unknownResult = true, idempotencyConflict = false) }
    }

    fun markIdempotencyConflict(itemId: String) {
        ops.computeIfPresent(itemId) { _, op -> op.copy(idempotencyConflict = true, unknownResult = false) }
    }

    fun clear(itemId: String) {
        ops.remove(itemId)
    }

    fun clearAll() {
        ops.clear()
    }
}
