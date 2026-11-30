package ru.vkysno.app.data.repository

import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import ru.vkysno.app.core.database.KitchenItemDao
import ru.vkysno.app.core.database.KitchenItemEntity
import ru.vkysno.app.core.database.OutboxDao
import ru.vkysno.app.core.database.OutboxOperationEntity
import ru.vkysno.app.core.database.OutboxOperationType
import ru.vkysno.app.core.database.OutboxStatus
import ru.vkysno.app.core.database.OutboxTargetKind
import ru.vkysno.app.core.database.RegisteredDeviceDao
import ru.vkysno.app.core.database.VkysnoDatabase
import ru.vkysno.app.core.sync.KitchenStatusPayloadFactory
import ru.vkysno.app.core.sync.KitchenTaskOutboxLinker
import ru.vkysno.app.core.sync.OutboxPayloadHasher
import ru.vkysno.app.core.sync.SyncEngine
import ru.vkysno.app.core.work.SyncCoordinator
import ru.vkysno.app.domain.kitchen.KitchenUpdateItemStatusUseCase
import ru.vkysno.app.domain.kitchen.KitchenUpdateResult
import ru.vkysno.app.domain.model.AppError
import ru.vkysno.app.domain.model.KitchenItem
import ru.vkysno.app.domain.model.KitchenItemStatus
import ru.vkysno.app.domain.model.KitchenStatusTransitions
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class KitchenUpdateItemStatusUseCaseImpl @Inject constructor(
    private val database: VkysnoDatabase,
    private val kitchenItemDao: KitchenItemDao,
    private val outboxDao: OutboxDao,
    private val deviceDao: RegisteredDeviceDao,
    private val payloadFactory: KitchenStatusPayloadFactory,
    private val taskOutboxLinker: KitchenTaskOutboxLinker,
    private val syncEngine: SyncEngine,
    private val syncCoordinator: SyncCoordinator,
) : KitchenUpdateItemStatusUseCase {

    override suspend fun execute(
        taskId: String,
        targetStatus: KitchenItemStatus,
    ): KitchenUpdateResult {
        val enqueue = enqueueIfNeeded(taskId, targetStatus)
        if (enqueue.error != null) {
            return when (val err = enqueue.error) {
                is AppError.Conflict -> KitchenUpdateResult.Conflict(
                    item = enqueue.item ?: syntheticItem(taskId),
                    operationId = enqueue.operationId.orEmpty(),
                    message = err.message,
                )
                else -> KitchenUpdateResult.Failed(err)
            }
        }
        if (enqueue.alreadyAtTarget) {
            return KitchenUpdateResult.Confirmed(
                enqueue.item ?: syntheticItem(taskId),
            )
        }
        val operationId = enqueue.operationId
            ?: return KitchenUpdateResult.Failed(AppError.Unknown("operation_id missing after enqueue"))

        syncCoordinator.requestSyncAfterEnqueue()

        try {
            syncEngine.flush()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Reflected in Room.
        }

        return readOutcome(taskId, operationId, targetStatus)
    }

    /**
     * Atomically inserts Outbox + updates localDesiredStatus for one KitchenTask.
     * Chains include unfinished LEGACY_ITEM ops uniquely bound to this task
     * (same OrderItem + station / device) and KITCHEN_TASK ops by taskId.
     */
    suspend fun enqueueIfNeeded(
        taskId: String,
        targetStatus: KitchenItemStatus,
    ): EnqueueOutcome {
        return try {
            database.withTransaction {
                val cached = kitchenItemDao.getById(taskId)
                    ?: throw EnqueueException(
                        AppError.Validation("Задача отсутствует в локальном кеше кухни"),
                    )
                val device = deviceDao.get()
                    ?: throw EnqueueException(AppError.Unauthorized)
                if (cached.stationCode.isNotBlank() &&
                    device.kitchenStationCode != null &&
                    cached.stationCode != device.kitchenStationCode
                ) {
                    throw EnqueueException(
                        AppError.Validation("Задача принадлежит другой станции"),
                    )
                }

                val kitchenOps = taskOutboxLinker.operationsForTask(
                    task = cached,
                    deviceStationCode = device.kitchenStationCode,
                )
                val unfinished = kitchenOps.filter { it.status.isUnfinished() }
                val blocking = unfinished.firstOrNull {
                    it.status == OutboxStatus.CONFLICT || it.status == OutboxStatus.FAILED_FINAL
                }
                if (blocking != null) {
                    throw EnqueueException(
                        AppError.Conflict(
                            code = "KITCHEN_CHAIN_BLOCKED",
                            message = "Предыдущая операция кухни в состоянии ${blocking.status}. " +
                                "Зависимые действия заблокированы.",
                        ),
                        operationId = blocking.operationId,
                        item = cached.toDomain(),
                    )
                }

                // Reuse identical unfinished KITCHEN_TASK op (same target + identity).
                val sameTarget = unfinished.lastOrNull { op ->
                    op.targetKind == OutboxTargetKind.KITCHEN_TASK &&
                        payloadFactory.fromJson(op.payload)?.status == targetStatus.name
                }
                if (sameTarget != null) {
                    val expectedPayload = payloadFactory.toJson(sameTarget.operationId, targetStatus)
                    val identityOk =
                        sameTarget.entityId == taskId &&
                            sameTarget.operationType == OutboxOperationType.KITCHEN_ITEM_STATUS &&
                            sameTarget.targetKind == OutboxTargetKind.KITCHEN_TASK &&
                            sameTarget.payload == expectedPayload &&
                            OutboxPayloadHasher.sha256Hex(sameTarget.payload) == sameTarget.payloadHash
                    if (!identityOk) {
                        throw EnqueueException(
                            AppError.Conflict(
                                code = "KITCHEN_OP_IDENTITY_MISMATCH",
                                message = "Несовпадение идентичности kitchen-операции " +
                                    "(operationId/entityId/payload/hash/taskId)",
                            ),
                            operationId = sameTarget.operationId,
                            item = cached.toDomain(),
                        )
                    }
                    return@withTransaction EnqueueOutcome(
                        operationId = sameTarget.operationId,
                        item = cached.toDomain(),
                    )
                }

                // Also reuse unfinished legacy op with same target (do not mint a duplicate
                // KITCHEN_TASK sibling while legacy PREPARING is still open for identical retry).
                val sameLegacyTarget = unfinished.lastOrNull { op ->
                    op.targetKind == OutboxTargetKind.LEGACY_ITEM &&
                        payloadFactory.fromJson(op.payload)?.status == targetStatus.name
                }
                if (sameLegacyTarget != null) {
                    val hashOk =
                        OutboxPayloadHasher.sha256Hex(sameLegacyTarget.payload) ==
                            sameLegacyTarget.payloadHash
                    if (!hashOk) {
                        throw EnqueueException(
                            AppError.Conflict(
                                code = "PAYLOAD_HASH_MISMATCH",
                                message = "Повреждён payloadHash legacy kitchen-операции",
                            ),
                            operationId = sameLegacyTarget.operationId,
                            item = cached.toDomain(),
                        )
                    }
                    return@withTransaction EnqueueOutcome(
                        operationId = sameLegacyTarget.operationId,
                        item = cached.toDomain(),
                    )
                }

                val tipUnfinished = unfinished.lastOrNull()
                val effectiveFrom = when {
                    tipUnfinished != null -> {
                        payloadFactory.fromJson(tipUnfinished.payload)?.status
                            ?.let { KitchenItemStatus.parse(it) }
                            ?: KitchenItemStatus.parse(cached.localDesiredStatus ?: cached.serverStatus)
                    }
                    cached.localDesiredStatus != null ->
                        KitchenItemStatus.parse(cached.localDesiredStatus)
                    else -> KitchenItemStatus.parse(cached.serverStatus)
                } ?: throw EnqueueException(
                    AppError.Unknown("Неизвестный локальный статус задачи"),
                    item = cached.toDomain(),
                )

                if (!KitchenStatusTransitions.canTransition(effectiveFrom, targetStatus) &&
                    effectiveFrom != targetStatus
                ) {
                    throw EnqueueException(
                        AppError.Validation(
                            "Переход $effectiveFrom → $targetStatus недопустим",
                        ),
                        item = cached.toDomain(),
                    )
                }
                if (effectiveFrom == targetStatus && tipUnfinished == null) {
                    return@withTransaction EnqueueOutcome(
                        operationId = null,
                        item = cached.toDomain(),
                        alreadyAtTarget = true,
                    )
                }

                val dependsOn = tipUnfinished?.operationId
                val operationId = UUID.randomUUID().toString()
                val payload = payloadFactory.toJson(operationId, targetStatus)
                val payloadHash = OutboxPayloadHasher.sha256Hex(payload)
                val now = System.currentTimeMillis()

                outboxDao.insert(
                    OutboxOperationEntity(
                        operationId = operationId,
                        deviceId = device.id,
                        operationType = OutboxOperationType.KITCHEN_ITEM_STATUS,
                        entityId = taskId,
                        payload = payload,
                        payloadHash = payloadHash,
                        createdAtEpochMs = now,
                        status = OutboxStatus.PENDING,
                        dependsOnOperationId = dependsOn,
                        targetKind = OutboxTargetKind.KITCHEN_TASK,
                    ),
                )
                kitchenItemDao.updateLocalDesired(
                    taskId = taskId,
                    localDesiredStatus = targetStatus.name,
                    updatedAtEpochMs = now,
                )
                val updated = kitchenItemDao.getById(taskId)!!.toDomain()
                EnqueueOutcome(operationId = operationId, item = updated)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: EnqueueException) {
            EnqueueOutcome(error = e.error, operationId = e.operationId, item = e.item)
        } catch (e: Exception) {
            EnqueueOutcome(error = AppError.Unknown("Не удалось сохранить kitchen-операцию: ${e.message}"))
        }
    }

    private suspend fun readOutcome(
        taskId: String,
        operationId: String,
        targetStatus: KitchenItemStatus,
    ): KitchenUpdateResult {
        val cached = kitchenItemDao.getById(taskId)
            ?: return KitchenUpdateResult.Failed(AppError.Unknown("Задача исчезла из кеша"))
        val item = cached.toDomain()
        if (cached.serverStatus == targetStatus.name &&
            (cached.localDesiredStatus == null || cached.localDesiredStatus == targetStatus.name)
        ) {
            val op = outboxDao.getById(operationId)
            if (op == null || op.status == OutboxStatus.CONFIRMED) {
                return KitchenUpdateResult.Confirmed(item.copy(status = targetStatus))
            }
        }
        val op = outboxDao.getById(operationId)
            ?: return KitchenUpdateResult.Failed(AppError.Unknown("Outbox kitchen не найден"))

        return when (op.status) {
            OutboxStatus.CONFIRMED -> KitchenUpdateResult.Confirmed(
                item.copy(status = KitchenItemStatus.parse(cached.serverStatus) ?: targetStatus),
            )
            OutboxStatus.CONFLICT -> KitchenUpdateResult.Conflict(
                item = item,
                operationId = operationId,
                message = op.lastError ?: "Конфликт смены статуса кухни",
            )
            OutboxStatus.FAILED_FINAL -> KitchenUpdateResult.Failed(
                AppError.Validation(op.lastError ?: "Смена статуса отклонена"),
            )
            OutboxStatus.UNKNOWN_RESULT -> KitchenUpdateResult.UnknownResult(
                item = item,
                operationId = operationId,
                targetStatus = targetStatus,
                message = op.lastError ?: "Результат смены статуса неизвестен",
            )
            OutboxStatus.PENDING,
            OutboxStatus.RETRY_WAIT,
            OutboxStatus.IN_PROGRESS,
            -> KitchenUpdateResult.AwaitingSync(
                item = item,
                operationId = operationId,
                targetStatus = targetStatus,
            )
        }
    }

    private fun OutboxStatus.isUnfinished(): Boolean =
        this == OutboxStatus.PENDING ||
            this == OutboxStatus.IN_PROGRESS ||
            this == OutboxStatus.RETRY_WAIT ||
            this == OutboxStatus.UNKNOWN_RESULT ||
            this == OutboxStatus.CONFLICT ||
            this == OutboxStatus.FAILED_FINAL

    private fun KitchenItemEntity.toDomain(): KitchenItem =
        KitchenItem(
            id = taskId,
            orderItemId = orderItemId,
            orderId = orderId,
            orderNumber = orderNumber,
            productName = productName,
            quantity = quantity,
            comment = comment,
            status = KitchenItemStatus.parse(serverStatus) ?: KitchenItemStatus.NEW,
            stationCode = stationCode,
            createdAt = createdAt,
        )

    private fun syntheticItem(taskId: String) = KitchenItem(
        id = taskId,
        orderItemId = "",
        orderId = "",
        orderNumber = 0,
        productName = "",
        quantity = 0,
        comment = "",
        status = KitchenItemStatus.NEW,
        stationCode = "",
        createdAt = "",
    )

    data class EnqueueOutcome(
        val operationId: String? = null,
        val item: KitchenItem? = null,
        val error: AppError? = null,
        val alreadyAtTarget: Boolean = false,
    )

    private class EnqueueException(
        val error: AppError,
        val operationId: String? = null,
        val item: KitchenItem? = null,
    ) : Exception(error.toString())
}
