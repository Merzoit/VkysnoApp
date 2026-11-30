package ru.vkysno.app.domain.model

enum class KitchenItemStatus {
    NEW,
    PREPARING,
    READY,
    CANCELLED,
    ;

    companion object {
        fun parse(raw: String): KitchenItemStatus? =
            entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }
    }
}

/**
 * Domain view of a kitchen board row = one [KitchenTask].
 *
 * [id] is always the task UUID (never the commercial order-item UUID).
 */
data class KitchenItem(
    val id: String,
    val orderItemId: String,
    val orderId: String,
    val orderNumber: Long,
    val productName: String,
    val quantity: Int,
    val comment: String,
    val status: KitchenItemStatus,
    val stationCode: String,
    val createdAt: String,
)

data class KitchenBoard(
    val stationCode: String,
    val items: List<KitchenItem>,
) {
    val newItems: List<KitchenItem> get() = items.filter { it.status == KitchenItemStatus.NEW }
    val preparingItems: List<KitchenItem> get() = items.filter { it.status == KitchenItemStatus.PREPARING }
    val readyItems: List<KitchenItem> get() = items.filter { it.status == KitchenItemStatus.READY }
    val cancelledItems: List<KitchenItem> get() = items.filter { it.status == KitchenItemStatus.CANCELLED }
}

data class KitchenStatusUpdateDraft(
    val taskId: String,
    val targetStatus: KitchenItemStatus,
    val operationId: String,
)

/** In-flight status change kept for identical retries after unknown outcomes. */
data class PendingKitchenStatusOp(
    /** KitchenTask UUID (legacy in-memory ops may still use OrderItem UUID). */
    val itemId: String,
    val targetStatus: KitchenItemStatus,
    val operationId: String,
    /** Status observed when the operation was first started (for reconciliation). */
    val baselineStatus: KitchenItemStatus,
    val unknownResult: Boolean = false,
    val idempotencyConflict: Boolean = false,
)

object KitchenStatusTransitions {
    private val allowed: Map<KitchenItemStatus, Set<KitchenItemStatus>> = mapOf(
        KitchenItemStatus.NEW to setOf(KitchenItemStatus.PREPARING, KitchenItemStatus.CANCELLED),
        KitchenItemStatus.PREPARING to setOf(KitchenItemStatus.READY, KitchenItemStatus.CANCELLED),
        KitchenItemStatus.READY to emptySet(),
        KitchenItemStatus.CANCELLED to emptySet(),
    )

    fun canTransition(from: KitchenItemStatus, to: KitchenItemStatus): Boolean {
        if (from == to) return true // server no-op
        return to in (allowed[from] ?: emptySet())
    }

    fun actionsFor(status: KitchenItemStatus): List<KitchenItemStatus> =
        (allowed[status] ?: emptySet()).toList()
}
