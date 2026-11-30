package ru.vkysno.app.domain.operator

import ru.vkysno.app.domain.model.CreateOrderDraft

/**
 * Unified operator create path: Room LocalOrder + Outbox, then SyncEngine.flush().
 */
interface OperatorCreateOrderUseCase {
    suspend fun execute(draft: CreateOrderDraft): OperatorCreateResult
}
