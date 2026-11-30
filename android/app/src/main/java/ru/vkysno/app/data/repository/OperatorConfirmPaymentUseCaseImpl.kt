package ru.vkysno.app.data.repository

import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import ru.vkysno.app.core.database.LocalOrderDao
import ru.vkysno.app.core.database.LocalOrderSyncStatus
import ru.vkysno.app.core.database.OutboxDao
import ru.vkysno.app.core.database.OutboxOperationEntity
import ru.vkysno.app.core.database.OutboxOperationType
import ru.vkysno.app.core.database.OutboxStatus
import ru.vkysno.app.core.database.RegisteredDeviceDao
import ru.vkysno.app.core.database.VkysnoDatabase
import ru.vkysno.app.core.sync.ConfirmPaymentPayloadFactory
import ru.vkysno.app.core.sync.OutboxPayloadHasher
import ru.vkysno.app.core.sync.SyncEngine
import ru.vkysno.app.core.work.SyncCoordinator
import ru.vkysno.app.domain.model.AppError
import ru.vkysno.app.domain.model.ConfirmPaymentDraft
import ru.vkysno.app.domain.model.OrderSummary
import ru.vkysno.app.domain.operator.OperatorConfirmPaymentUseCase
import ru.vkysno.app.domain.operator.OperatorConfirmResult
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class OperatorConfirmPaymentUseCaseImpl @Inject constructor(
    private val database: VkysnoDatabase,
    private val localOrderDao: LocalOrderDao,
    private val outboxDao: OutboxDao,
    private val deviceDao: RegisteredDeviceDao,
    private val payloadFactory: ConfirmPaymentPayloadFactory,
    private val syncEngine: SyncEngine,
    private val syncCoordinator: SyncCoordinator,
) : OperatorConfirmPaymentUseCase {

    override suspend fun execute(
        draft: ConfirmPaymentDraft,
        createOperationId: String,
    ): OperatorConfirmResult {
        val enqueueError = enqueueIfNeeded(draft, createOperationId)
        if (enqueueError != null) {
            return if (
                enqueueError is AppError.Conflict &&
                (
                    enqueueError.code == "IDEMPOTENCY_CONFLICT" ||
                        enqueueError.code == "LOCAL_STATE_CONFLICT"
                    )
            ) {
                OperatorConfirmResult.Conflict(
                    orderUuid = draft.orderId,
                    paymentOperationId = draft.operationId,
                    message = enqueueError.message,
                )
            } else {
                OperatorConfirmResult.Failed(enqueueError)
            }
        }

        syncCoordinator.requestSyncAfterEnqueue()

        try {
            syncEngine.flush()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Reflected in Room.
        }

        return readOutcome(draft)
    }

    /**
     * Payment outbox only after LocalOrder SYNCED. Integrity-checked idempotent enqueue.
     */
    suspend fun enqueueIfNeeded(
        draft: ConfirmPaymentDraft,
        createOperationId: String,
    ): AppError? {
        val expectedPayload = payloadFactory.toJson(draft)
        val expectedHash = OutboxPayloadHasher.sha256Hex(expectedPayload)

        return try {
            database.withTransaction {
                val order = localOrderDao.getOrder(draft.orderId)
                    ?: throw EnqueueConflictException(
                        AppError.Validation("Локальный заказ не найден"),
                    )
                if (order.syncStatus != LocalOrderSyncStatus.SYNCED) {
                    throw EnqueueConflictException(
                        AppError.Validation(
                            "Оплату можно подтвердить только после синхронизации заказа",
                        ),
                    )
                }
                if (order.paymentStatus == "PAID") {
                    // Already mirrored as paid — treat as success path via readOutcome.
                    return@withTransaction null
                }

                val createOp = outboxDao.getById(createOperationId)
                if (createOp == null ||
                    createOp.operationType != OutboxOperationType.ORDER_CREATE ||
                    createOp.entityId != draft.orderId ||
                    createOp.status != OutboxStatus.CONFIRMED
                ) {
                    throw EnqueueConflictException(
                        AppError.Validation(
                            "Нет подтверждённой create-операции для оплаты",
                        ),
                    )
                }

                val existingOp = outboxDao.getById(draft.operationId)
                val paymentOps = outboxDao.getByEntityId(draft.orderId)
                    .filter { it.operationType == OutboxOperationType.ORDER_CONFIRM_PAYMENT }

                if (existingOp != null) {
                    verifyExistingPayment(draft, existingOp, expectedHash, createOperationId)
                        ?.let { throw EnqueueConflictException(it) }
                    return@withTransaction null
                }

                // Unknown / in-flight payment without this operationId → block new mint.
                val blocking = paymentOps.firstOrNull { op ->
                    op.status == OutboxStatus.UNKNOWN_RESULT ||
                        op.status == OutboxStatus.IN_PROGRESS ||
                        op.status == OutboxStatus.PENDING ||
                        op.status == OutboxStatus.RETRY_WAIT ||
                        op.status == OutboxStatus.CONFLICT
                }
                if (blocking != null) {
                    throw EnqueueConflictException(
                        AppError.Conflict(
                            code = if (blocking.status == OutboxStatus.CONFLICT) {
                                "IDEMPOTENCY_CONFLICT"
                            } else {
                                "LOCAL_STATE_CONFLICT"
                            },
                            message = "Уже есть незавершённая операция оплаты " +
                                "(${blocking.operationId}). Повторите её, не создавая новую.",
                        ),
                    )
                }

                // FAILED_FINAL previous ops are left as history; new operationId allowed.
                val deviceId = deviceDao.get()?.id
                    ?: throw EnqueueConflictException(AppError.Unauthorized)

                val now = System.currentTimeMillis()
                outboxDao.insert(
                    OutboxOperationEntity(
                        operationId = draft.operationId,
                        deviceId = deviceId,
                        operationType = OutboxOperationType.ORDER_CONFIRM_PAYMENT,
                        entityId = draft.orderId,
                        payload = expectedPayload,
                        payloadHash = expectedHash,
                        createdAtEpochMs = now,
                        status = OutboxStatus.PENDING,
                        dependsOnOperationId = createOperationId,
                    ),
                )
                // Local payment mirror stays UNPAID until server CONFIRMED.
                null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: EnqueueConflictException) {
            e.error
        } catch (e: Exception) {
            AppError.Unknown("Не удалось сохранить оплату локально: ${e.message}")
        }
    }

    private fun verifyExistingPayment(
        draft: ConfirmPaymentDraft,
        op: OutboxOperationEntity,
        expectedHash: String,
        createOperationId: String,
    ): AppError? {
        if (op.operationType != OutboxOperationType.ORDER_CONFIRM_PAYMENT) {
            return mismatch("operationType")
        }
        if (op.entityId != draft.orderId) {
            return mismatch("entityId")
        }
        if (op.operationId != draft.operationId) {
            return mismatch("operationId")
        }
        if (op.dependsOnOperationId != createOperationId) {
            return mismatch("dependsOnOperationId")
        }
        val storedHash = OutboxPayloadHasher.sha256Hex(op.payload)
        if (storedHash != op.payloadHash) {
            return AppError.Conflict(
                code = "PAYLOAD_HASH_MISMATCH",
                message = "Сохранённый payment payload не совпадает с payloadHash.",
            )
        }
        if (op.payloadHash != expectedHash) {
            return AppError.Conflict(
                code = "LOCAL_STATE_CONFLICT",
                message = "Повторный enqueue оплаты с другим payload запрещён.",
            )
        }
        val dto = payloadFactory.fromJson(op.payload)
            ?: return AppError.Conflict(
                code = "PAYLOAD_DECODE",
                message = "Не удалось разобрать payment payload.",
            )
        if (dto.operationId != draft.operationId) {
            return mismatch("payload.operation_id")
        }
        return null
    }

    private fun mismatch(field: String): AppError =
        AppError.Conflict(
            code = "LOCAL_STATE_CONFLICT",
            message = "Несоответствие локальных записей payment ($field).",
        )

    private suspend fun readOutcome(draft: ConfirmPaymentDraft): OperatorConfirmResult {
        val order = localOrderDao.getOrder(draft.orderId)
            ?: return OperatorConfirmResult.Failed(
                AppError.Unknown("Локальный заказ не найден после payment enqueue"),
            )
        if (order.paymentStatus == "PAID") {
            val number = order.serverNumber
                ?: return OperatorConfirmResult.AwaitingSync(
                    orderUuid = order.orderUuid,
                    paymentOperationId = draft.operationId,
                )
            return OperatorConfirmResult.Confirmed(
                OrderSummary(
                    id = order.orderUuid,
                    number = number,
                    paymentStatus = order.paymentStatus,
                    cookingStatus = "NEW",
                    subtotalKopecks = order.serverTotalKopecks ?: order.previewTotalKopecks,
                    discountTotalKopecks = 0,
                    totalKopecks = order.serverTotalKopecks ?: order.previewTotalKopecks,
                    paymentMethod = draft.paymentMethod,
                    comment = "",
                ),
            )
        }

        val op = outboxDao.getById(draft.operationId)
            ?: return OperatorConfirmResult.Failed(
                AppError.Unknown("Payment outbox не найден"),
            )

        return when (op.status) {
            OutboxStatus.CONFIRMED -> {
                // Mirror lag — still treat as awaiting until paymentStatus updates.
                OperatorConfirmResult.AwaitingSync(
                    orderUuid = draft.orderId,
                    paymentOperationId = draft.operationId,
                )
            }
            OutboxStatus.CONFLICT -> OperatorConfirmResult.Conflict(
                orderUuid = draft.orderId,
                paymentOperationId = draft.operationId,
                message = op.lastError ?: "Конфликт подтверждения оплаты",
            )
            OutboxStatus.FAILED_FINAL -> OperatorConfirmResult.Failed(
                AppError.Validation(op.lastError ?: "Подтверждение оплаты отклонено"),
            )
            OutboxStatus.UNKNOWN_RESULT -> OperatorConfirmResult.UnknownResult(
                orderUuid = draft.orderId,
                paymentOperationId = draft.operationId,
                message = op.lastError ?: "Результат оплаты неизвестен",
            )
            OutboxStatus.PENDING,
            OutboxStatus.RETRY_WAIT,
            OutboxStatus.IN_PROGRESS,
            -> OperatorConfirmResult.AwaitingSync(
                orderUuid = draft.orderId,
                paymentOperationId = draft.operationId,
            )
        }
    }

    private class EnqueueConflictException(val error: AppError) : Exception(error.toString())
}
