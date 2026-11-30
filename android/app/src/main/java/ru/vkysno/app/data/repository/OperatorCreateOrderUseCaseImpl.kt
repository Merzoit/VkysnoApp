package ru.vkysno.app.data.repository

import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import ru.vkysno.app.core.database.LocalOrderDao
import ru.vkysno.app.core.database.LocalOrderEntity
import ru.vkysno.app.core.database.LocalOrderItemEntity
import ru.vkysno.app.core.database.LocalOrderSyncStatus
import ru.vkysno.app.core.database.OutboxDao
import ru.vkysno.app.core.database.OutboxOperationEntity
import ru.vkysno.app.core.database.OutboxOperationType
import ru.vkysno.app.core.database.OutboxStatus
import ru.vkysno.app.core.database.RegisteredDeviceDao
import ru.vkysno.app.core.database.VkysnoDatabase
import ru.vkysno.app.core.sync.CreateOrderPayloadFactory
import ru.vkysno.app.core.sync.OutboxPayloadHasher
import ru.vkysno.app.core.sync.SyncEngine
import ru.vkysno.app.domain.model.AppError
import ru.vkysno.app.domain.model.CreateOrderDraft
import ru.vkysno.app.domain.model.OrderSummary
import ru.vkysno.app.domain.operator.OperatorCreateOrderUseCase
import ru.vkysno.app.domain.operator.OperatorCreateResult
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class OperatorCreateOrderUseCaseImpl @Inject constructor(
    private val database: VkysnoDatabase,
    private val localOrderDao: LocalOrderDao,
    private val outboxDao: OutboxDao,
    private val deviceDao: RegisteredDeviceDao,
    private val payloadFactory: CreateOrderPayloadFactory,
    private val syncEngine: SyncEngine,
) : OperatorCreateOrderUseCase {

    override suspend fun execute(draft: CreateOrderDraft): OperatorCreateResult {
        if (draft.items.isEmpty()) {
            return OperatorCreateResult.Failed(AppError.Validation("Корзина пуста"))
        }

        val enqueueError = enqueueIfNeeded(draft)
        if (enqueueError != null) {
            return OperatorCreateResult.Failed(enqueueError)
        }

        try {
            syncEngine.flush()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Flush failures are reflected in Room outbox / local order status.
        }

        return readOutcome(draft)
    }

    /**
     * Idempotent: if LocalOrder + Outbox already exist for this draft, skip insert.
     * Order + items + Outbox are written in one transaction.
     */
    suspend fun enqueueIfNeeded(draft: CreateOrderDraft): AppError? {
        val existingOrder = localOrderDao.getOrder(draft.orderId)
        val existingOp = outboxDao.getById(draft.operationId)
        if (existingOrder != null && existingOp != null) {
            return null
        }
        if (existingOrder != null || existingOp != null) {
            return AppError.Unknown(
                "Несогласованное локальное состояние create (order/outbox). Требуется разбор.",
            )
        }

        val deviceId = deviceDao.get()?.id
            ?: return AppError.Unauthorized

        val payload = payloadFactory.toJson(draft)
        val payloadHash = OutboxPayloadHasher.sha256Hex(payload)
        val now = System.currentTimeMillis()

        val order = LocalOrderEntity(
            orderUuid = draft.orderId,
            serverNumber = null,
            syncStatus = LocalOrderSyncStatus.PENDING_SYNC,
            paymentStatus = "UNPAID",
            previewTotalKopecks = draft.items.sumOf { it.unitPriceKopecks * it.quantity },
            serverTotalKopecks = null,
            menuVersion = draft.menuVersion,
            clientCreatedAt = draft.clientCreatedAt,
            createOperationId = draft.operationId,
            createPayloadHash = payloadHash,
            createdAtEpochMs = now,
            updatedAtEpochMs = now,
        )
        val items = draft.items.map { item ->
            LocalOrderItemEntity(
                itemUuid = item.itemId,
                orderUuid = draft.orderId,
                productId = item.productId,
                productNameSnapshot = item.productName,
                unitPriceKopecks = item.unitPriceKopecks,
                kitchenStationId = item.kitchenStationCode,
                kitchenStationCode = item.kitchenStationCode,
                quantity = item.quantity,
                comment = item.comment,
                menuVersion = item.menuVersion,
            )
        }
        val outbox = OutboxOperationEntity(
            operationId = draft.operationId,
            deviceId = deviceId,
            operationType = OutboxOperationType.ORDER_CREATE,
            entityId = draft.orderId,
            payload = payload,
            payloadHash = payloadHash,
            createdAtEpochMs = now,
            status = OutboxStatus.PENDING,
        )

        return try {
            database.withTransaction {
                localOrderDao.insertOrder(order)
                localOrderDao.insertItems(items)
                outboxDao.insert(outbox)
            }
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppError.Unknown("Не удалось сохранить заказ локально: ${e.message}")
        }
    }

    private suspend fun readOutcome(draft: CreateOrderDraft): OperatorCreateResult {
        val order = localOrderDao.getOrder(draft.orderId)
            ?: return OperatorCreateResult.Failed(
                AppError.Unknown("Локальный заказ не найден после enqueue"),
            )
        val op = outboxDao.getById(draft.operationId)

        return when (order.syncStatus) {
            LocalOrderSyncStatus.SYNCED -> {
                val number = order.serverNumber
                    ?: return OperatorCreateResult.AwaitingSync(
                        orderUuid = order.orderUuid,
                        createOperationId = draft.operationId,
                        previewTotalKopecks = order.previewTotalKopecks,
                        syncStatus = order.syncStatus,
                    )
                OperatorCreateResult.Synced(
                    OrderSummary(
                        id = order.orderUuid,
                        number = number,
                        paymentStatus = order.paymentStatus,
                        cookingStatus = "NEW",
                        subtotalKopecks = order.serverTotalKopecks ?: order.previewTotalKopecks,
                        discountTotalKopecks = 0,
                        totalKopecks = order.serverTotalKopecks ?: order.previewTotalKopecks,
                        paymentMethod = null,
                        comment = draft.comment,
                    ),
                )
            }
            LocalOrderSyncStatus.CONFLICT -> OperatorCreateResult.Conflict(
                orderUuid = order.orderUuid,
                createOperationId = draft.operationId,
                previewTotalKopecks = order.previewTotalKopecks,
                message = op?.lastError ?: "Конфликт синхронизации заказа",
            )
            LocalOrderSyncStatus.FAILED_FINAL -> OperatorCreateResult.Failed(
                AppError.Validation(op?.lastError ?: "Создание заказа отклонено"),
            )
            LocalOrderSyncStatus.PENDING_SYNC,
            LocalOrderSyncStatus.DRAFT,
            -> OperatorCreateResult.AwaitingSync(
                orderUuid = order.orderUuid,
                createOperationId = draft.operationId,
                previewTotalKopecks = order.previewTotalKopecks,
                syncStatus = order.syncStatus,
            )
        }
    }
}
