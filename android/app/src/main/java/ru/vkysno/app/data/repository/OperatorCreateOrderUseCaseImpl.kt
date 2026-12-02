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
import ru.vkysno.app.core.work.SyncCoordinator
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
    private val syncCoordinator: SyncCoordinator,
) : OperatorCreateOrderUseCase {

    override suspend fun execute(draft: CreateOrderDraft): OperatorCreateResult {
        if (draft.items.isEmpty()) {
            return OperatorCreateResult.Failed(AppError.Validation("Корзина пуста"))
        }

        val enqueueError = enqueueIfNeeded(draft)
        if (enqueueError != null) {
            return OperatorCreateResult.Failed(enqueueError)
        }

        // After successful Room commit — durable background sync (coexists with flush below).
        syncCoordinator.requestSyncAfterEnqueue()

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
     * Idempotent enqueue with integrity verification inside one Room transaction.
     * Matching LocalOrder + Outbox are reused; mismatch / partial state → conflict error
     * (no new operation, no HTTP).
     */
    suspend fun enqueueIfNeeded(draft: CreateOrderDraft): AppError? {
        val expectedPayload = payloadFactory.toJson(draft)
        val expectedHash = OutboxPayloadHasher.sha256Hex(expectedPayload)

        return try {
            database.withTransaction {
                val existingOrder = localOrderDao.getOrder(draft.orderId)
                val existingOp = outboxDao.getById(draft.operationId)

                when {
                    existingOrder != null && existingOp != null -> {
                        verifyExistingCreate(draft, existingOrder, existingOp, expectedHash)
                            ?.let { throw EnqueueConflictException(it) }
                        // Fully matching — reuse without insert.
                        null
                    }
                    existingOrder != null || existingOp != null -> {
                        throw EnqueueConflictException(
                            AppError.Conflict(
                                code = "LOCAL_STATE_CONFLICT",
                                message = "Несогласованное локальное состояние create (order/outbox).",
                            ),
                        )
                    }
                    else -> {
                        // Also reject if another create outbox already exists for this entity.
                        val otherOps = outboxDao.getByEntityId(draft.orderId)
                            .filter { it.operationType == OutboxOperationType.ORDER_CREATE }
                        if (otherOps.isNotEmpty()) {
                            throw EnqueueConflictException(
                                AppError.Conflict(
                                    code = "LOCAL_STATE_CONFLICT",
                                    message = "Для заказа уже есть другая create-операция.",
                                ),
                            )
                        }

                        val deviceId = deviceDao.get()?.id
                            ?: throw EnqueueConflictException(AppError.Unauthorized)
                        val customer = draft.customerLocalId?.let { localId ->
                            database.localCustomerDao().get(localId)?.takeIf {
                                it.deviceId == deviceId && it.customerStatus == "ACTIVE" &&
                                    it.syncStatus !in setOf("CONFLICT", "FAILED")
                            } ?: throw EnqueueConflictException(AppError.Validation("Клиент недоступен для заказа"))
                        }

                        val now = System.currentTimeMillis()
                        val order = LocalOrderEntity(
                            orderUuid = draft.orderId,
                            serverNumber = null,
                            syncStatus = LocalOrderSyncStatus.PENDING_SYNC,
                            paymentStatus = "UNPAID",
                            previewTotalKopecks = draft.items.sumOf {
                                it.unitPriceKopecks * it.quantity
                            },
                            serverTotalKopecks = null,
                            menuVersion = draft.menuVersion,
                            clientCreatedAt = draft.clientCreatedAt,
                            createOperationId = draft.operationId,
                            createPayloadHash = expectedHash,
                            createdAtEpochMs = now,
                            updatedAtEpochMs = now,
                            customerLocalId = customer?.localId,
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
                            payload = expectedPayload,
                            payloadHash = expectedHash,
                            createdAtEpochMs = now,
                            status = OutboxStatus.PENDING,
                            dependsOnOperationId = customer?.operationId,
                        )
                        localOrderDao.insertOrder(order)
                        localOrderDao.insertItems(items)
                        outboxDao.insert(outbox)
                        null
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: EnqueueConflictException) {
            e.error
        } catch (e: Exception) {
            AppError.Unknown("Не удалось сохранить заказ локально: ${e.message}")
        }
    }

    private fun verifyExistingCreate(
        draft: CreateOrderDraft,
        order: LocalOrderEntity,
        op: OutboxOperationEntity,
        expectedHash: String,
    ): AppError? {
        if (order.orderUuid != draft.orderId) {
            return mismatch("orderUuid")
        }
        if (order.customerLocalId != draft.customerLocalId) {
            return mismatch("order.customerLocalId")
        }
        if (order.createOperationId != draft.operationId) {
            return mismatch("createOperationId")
        }
        if (op.operationId != draft.operationId) {
            return mismatch("operationId")
        }
        if (op.operationType != OutboxOperationType.ORDER_CREATE) {
            return mismatch("operationType")
        }
        if (op.entityId != draft.orderId) {
            return mismatch("entityId")
        }
        val storedHash = OutboxPayloadHasher.sha256Hex(op.payload)
        if (storedHash != op.payloadHash) {
            return AppError.Conflict(
                code = "PAYLOAD_HASH_MISMATCH",
                message = "Сохранённый payload не совпадает с payloadHash.",
            )
        }
        if (op.payloadHash != expectedHash || order.createPayloadHash != expectedHash) {
            return AppError.Conflict(
                code = "LOCAL_STATE_CONFLICT",
                message = "Повторный enqueue с другим payload для той же операции запрещён.",
            )
        }
        val dto = payloadFactory.fromJson(op.payload)
            ?: return AppError.Conflict(
                code = "PAYLOAD_DECODE",
                message = "Не удалось разобрать сохранённый create payload.",
            )
        if (dto.operationId != draft.operationId || dto.id != draft.orderId) {
            return mismatch("payload.ids")
        }
        return null
    }

    private fun mismatch(field: String): AppError =
        AppError.Conflict(
            code = "LOCAL_STATE_CONFLICT",
            message = "Несоответствие локальных записей create ($field).",
        )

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
            -> {
                if (op?.status == OutboxStatus.UNKNOWN_RESULT) {
                    OperatorCreateResult.UnknownResult(
                        orderUuid = order.orderUuid,
                        createOperationId = draft.operationId,
                        previewTotalKopecks = order.previewTotalKopecks,
                        message = op.lastError ?: "Результат создания заказа неизвестен",
                    )
                } else {
                    OperatorCreateResult.AwaitingSync(
                        orderUuid = order.orderUuid,
                        createOperationId = draft.operationId,
                        previewTotalKopecks = order.previewTotalKopecks,
                        syncStatus = order.syncStatus,
                    )
                }
            }
        }
    }

    private class EnqueueConflictException(val error: AppError) : Exception(error.toString())
}
