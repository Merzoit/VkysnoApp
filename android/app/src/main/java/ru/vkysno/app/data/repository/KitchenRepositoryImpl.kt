package ru.vkysno.app.data.repository

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import ru.vkysno.app.core.database.KitchenItemDao
import ru.vkysno.app.core.database.KitchenItemEntity
import ru.vkysno.app.core.database.OutboxDao
import ru.vkysno.app.core.database.OutboxOperationType
import ru.vkysno.app.core.database.OutboxStatus
import ru.vkysno.app.core.database.OutboxTargetKind
import ru.vkysno.app.core.database.RegisteredDeviceDao
import ru.vkysno.app.core.sync.KitchenStatusPayloadFactory
import ru.vkysno.app.data.remote.NetworkErrorMapper
import ru.vkysno.app.data.remote.VkysnoApi
import ru.vkysno.app.data.remote.dto.KitchenItemDto
import ru.vkysno.app.data.remote.dto.KitchenStatusUpdateRequestDto
import ru.vkysno.app.domain.model.AppError
import ru.vkysno.app.domain.model.KitchenBoard
import ru.vkysno.app.domain.model.KitchenItem
import ru.vkysno.app.domain.model.KitchenItemStatus
import ru.vkysno.app.domain.model.KitchenStatusUpdateDraft
import ru.vkysno.app.domain.repository.KitchenRepository
import ru.vkysno.app.domain.repository.Result
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Kitchen board REST + Room cache of KitchenTask rows.
 * Mutations go through [ru.vkysno.app.domain.kitchen.KitchenUpdateItemStatusUseCase].
 * [updateStatus] remains a low-level HTTP helper (tasks endpoint) for tests.
 */
@Singleton
class KitchenRepositoryImpl @Inject constructor(
    private val api: VkysnoApi,
    private val errorMapper: NetworkErrorMapper,
    private val kitchenItemDao: KitchenItemDao,
    private val outboxDao: OutboxDao,
    private val deviceDao: RegisteredDeviceDao,
    private val payloadFactory: KitchenStatusPayloadFactory,
) : KitchenRepository {

    override suspend fun loadBoard(): Result<KitchenBoard> {
        return try {
            coroutineScope {
                val activeDeferred = async { api.kitchenOrders(status = null) }
                val readyDeferred = async { api.kitchenOrders(status = "READY") }
                val cancelledDeferred = async { api.kitchenOrders(status = "CANCELLED") }

                val activeResp = activeDeferred.await()
                if (!activeResp.isSuccessful) {
                    return@coroutineScope fallbackBoard(
                        errorMapper.fromHttp(activeResp.code(), activeResp.errorBody()),
                    )
                }
                val readyResp = readyDeferred.await()
                if (!readyResp.isSuccessful) {
                    return@coroutineScope fallbackBoard(
                        errorMapper.fromHttp(readyResp.code(), readyResp.errorBody()),
                    )
                }
                val cancelledResp = cancelledDeferred.await()
                if (!cancelledResp.isSuccessful) {
                    return@coroutineScope fallbackBoard(
                        errorMapper.fromHttp(cancelledResp.code(), cancelledResp.errorBody()),
                    )
                }

                val activeBody = activeResp.body()
                    ?: return@coroutineScope fallbackBoard(AppError.Unknown("Пустой ответ kitchen/orders"))
                val readyBody = readyResp.body()
                    ?: return@coroutineScope fallbackBoard(AppError.Unknown("Пустой ответ kitchen/orders READY"))
                val cancelledBody = cancelledResp.body()
                    ?: return@coroutineScope fallbackBoard(AppError.Unknown("Пустой ответ kitchen/orders CANCELLED"))

                val merged = LinkedHashMap<String, KitchenItem>()
                (activeBody.items + readyBody.items + cancelledBody.items).forEach { dto ->
                    val item = dto.toDomain(fallbackStation = activeBody.station) ?: return@forEach
                    merged[item.id] = item
                }
                val station = activeBody.station
                upsertCachePreservingDesired(station, merged.values.toList())
                Result.Success(
                    KitchenBoard(
                        stationCode = station,
                        items = merged.values.sortedWith(
                            compareBy<KitchenItem> { it.createdAt }.thenBy { it.id },
                        ),
                    ),
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            fallbackBoard(errorMapper.fromThrowable(e))
        }
    }

    override suspend fun getItem(itemId: String): Result<KitchenItem> {
        // itemId is treated as KitchenTask UUID for the explicit tasks endpoint.
        return try {
            val response = api.kitchenTask(itemId)
            if (!response.isSuccessful) {
                val cached = kitchenItemDao.getById(itemId)?.toDomain()
                if (cached != null && response.code() in 500..599) {
                    return Result.Success(cached)
                }
                return Result.Failure(errorMapper.fromHttp(response.code(), response.errorBody()))
            }
            val dto = response.body()
                ?: return Result.Failure(AppError.Unknown("Пустой ответ kitchen/tasks"))
            val station = deviceDao.get()?.kitchenStationCode.orEmpty()
            val item = dto.toDomain(fallbackStation = station)
                ?: return Result.Failure(AppError.Unknown("Неизвестный статус задачи: ${dto.status}"))
            upsertSinglePreservingDesired(item.stationCode.ifBlank { station }, item)
            Result.Success(item)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val cached = kitchenItemDao.getById(itemId)?.toDomain()
            if (cached != null) Result.Success(cached)
            else Result.Failure(errorMapper.fromThrowable(e))
        }
    }

    override suspend fun updateStatus(draft: KitchenStatusUpdateDraft): Result<KitchenItem> {
        return try {
            val response = api.updateKitchenTaskStatus(
                taskId = draft.taskId,
                body = KitchenStatusUpdateRequestDto(
                    status = draft.targetStatus.name,
                    operationId = draft.operationId,
                ),
            )
            if (!response.isSuccessful) {
                return Result.Failure(errorMapper.fromHttp(response.code(), response.errorBody()))
            }
            val dto = response.body()
                ?: return Result.Failure(AppError.Unknown("Пустой ответ status update"))
            val station = deviceDao.get()?.kitchenStationCode.orEmpty()
            val item = dto.toDomain(fallbackStation = station)
                ?: return Result.Failure(AppError.Unknown("Неизвестный статус задачи: ${dto.status}"))
            Result.Success(item)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.Failure(errorMapper.fromThrowable(e))
        }
    }

    private suspend fun fallbackBoard(error: AppError): Result<KitchenBoard> {
        val station = deviceDao.get()?.kitchenStationCode.orEmpty()
        if (station.isBlank()) return Result.Failure(error)
        val cached = kitchenItemDao.getByStation(station).map { it.toDomain() }
        if (cached.isEmpty()) return Result.Failure(error)
        return Result.Success(KitchenBoard(stationCode = station, items = cached))
    }

    private suspend fun upsertCachePreservingDesired(station: String, items: List<KitchenItem>) {
        val now = System.currentTimeMillis()
        val keepIds = mutableListOf<String>()
        for (item in items) {
            val desired = resolvePreservedDesired(item.id, item.status)
            kitchenItemDao.upsert(
                KitchenItemEntity(
                    taskId = item.id,
                    orderItemId = item.orderItemId,
                    orderId = item.orderId,
                    orderNumber = item.orderNumber,
                    productName = item.productName,
                    quantity = item.quantity,
                    comment = item.comment,
                    stationCode = item.stationCode.ifBlank { station },
                    serverStatus = item.status.name,
                    localDesiredStatus = desired,
                    createdAt = item.createdAt,
                    updatedAtEpochMs = now,
                    cachedAtEpochMs = now,
                ),
            )
            keepIds += item.id
        }
        // Drop vanished server tasks for this station only; keep unfinished outbox rows.
        val existing = kitchenItemDao.getByStation(station)
        for (row in existing) {
            if (row.taskId in keepIds) continue
            val unfinished = outboxDao.getByEntityId(row.taskId).any {
                it.operationType == OutboxOperationType.KITCHEN_ITEM_STATUS &&
                    it.status != OutboxStatus.CONFIRMED &&
                    it.status != OutboxStatus.FAILED_FINAL
            }
            if (!unfinished) {
                kitchenItemDao.delete(row.taskId)
            }
        }
    }

    private suspend fun upsertSinglePreservingDesired(station: String, item: KitchenItem) {
        val now = System.currentTimeMillis()
        val desired = resolvePreservedDesired(item.id, item.status)
        kitchenItemDao.upsert(
            KitchenItemEntity(
                taskId = item.id,
                orderItemId = item.orderItemId,
                orderId = item.orderId,
                orderNumber = item.orderNumber,
                productName = item.productName,
                quantity = item.quantity,
                comment = item.comment,
                stationCode = item.stationCode.ifBlank { station },
                serverStatus = item.status.name,
                localDesiredStatus = desired,
                createdAt = item.createdAt,
                updatedAtEpochMs = now,
                cachedAtEpochMs = now,
            ),
        )
    }

    /**
     * REST/WS refresh must NOT wipe unfinished local kitchen outbox intent for this task.
     */
    private suspend fun resolvePreservedDesired(
        taskId: String,
        @Suppress("UNUSED_PARAMETER") serverStatus: KitchenItemStatus,
    ): String? {
        val unfinished = outboxDao.getByEntityId(taskId)
            .filter {
                it.operationType == OutboxOperationType.KITCHEN_ITEM_STATUS &&
                    it.targetKind == OutboxTargetKind.KITCHEN_TASK &&
                    it.status != OutboxStatus.CONFIRMED &&
                    it.status != OutboxStatus.FAILED_FINAL
            }
            .maxByOrNull { it.createdAtEpochMs }
        if (unfinished == null) return null
        return payloadFactory.fromJson(unfinished.payload)?.status
            ?: kitchenItemDao.getById(taskId)?.localDesiredStatus
    }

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
}

internal fun KitchenItemDto.toDomain(fallbackStation: String = ""): KitchenItem? {
    val status = KitchenItemStatus.parse(status) ?: return null
    val taskId = resolvedTaskId()
    return KitchenItem(
        id = taskId,
        orderItemId = resolvedOrderItemId().orEmpty(),
        orderId = orderId,
        orderNumber = orderNumber,
        productName = productName,
        quantity = quantity,
        comment = comment,
        status = status,
        stationCode = kitchenStationCode?.takeIf { it.isNotBlank() } ?: fallbackStation,
        createdAt = createdAt,
    )
}
