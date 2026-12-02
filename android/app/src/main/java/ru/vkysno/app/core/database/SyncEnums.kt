package ru.vkysno.app.core.database

/** Local order sync lifecycle — not payment or cooking status. */
enum class LocalOrderSyncStatus {
    DRAFT,
    PENDING_SYNC,
    SYNCED,
    CONFLICT,
    FAILED_FINAL,
}

/** Durable outbox operation lifecycle (see docs/OFFLINE_SYNC_ARCHITECTURE.md §5). */
enum class OutboxStatus {
    PENDING,
    IN_PROGRESS,
    RETRY_WAIT,
    CONFIRMED,
    FAILED_FINAL,
    CONFLICT,
    UNKNOWN_RESULT,
}

/** MVP outbox operation types. */
enum class OutboxOperationType {
    ORDER_CREATE,
    ORDER_CONFIRM_PAYMENT,
    KITCHEN_ITEM_STATUS,
    CUSTOMER_REGISTER,
}

/**
 * Distinguishes kitchen outbox entityId meaning without UUID heuristics.
 *
 * [LEGACY_ITEM] — entityId is OrderItem UUID; HTTP `/kitchen/items/{id}/status/`.
 * [KITCHEN_TASK] — entityId is KitchenTask UUID; HTTP `/kitchen/tasks/{id}/status/`.
 */
enum class OutboxTargetKind {
    LEGACY_ITEM,
    KITCHEN_TASK,
}
