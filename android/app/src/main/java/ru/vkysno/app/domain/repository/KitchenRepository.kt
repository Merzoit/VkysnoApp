package ru.vkysno.app.domain.repository

import ru.vkysno.app.domain.model.KitchenBoard
import ru.vkysno.app.domain.model.KitchenItem
import ru.vkysno.app.domain.model.KitchenStatusUpdateDraft

interface KitchenRepository {
    suspend fun loadBoard(): Result<KitchenBoard>
    suspend fun getItem(itemId: String): Result<KitchenItem>
    suspend fun updateStatus(draft: KitchenStatusUpdateDraft): Result<KitchenItem>
}
