package ru.vkysno.app.data.repository

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import ru.vkysno.app.core.database.KitchenItemDao
import ru.vkysno.app.core.database.KitchenItemEntity
import ru.vkysno.app.core.database.OutboxDao
import ru.vkysno.app.core.database.OutboxOperationType
import ru.vkysno.app.core.database.OutboxStatus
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
 * Kitchen board REST + Room cache.
 * Kitchen Board UI mutations go through [ru.vkysno.app.domain.kitchen.KitchenUpdateItemStatusUseCase]
 * (Outbox + SyncEngine). [updateStatus] remains as a low-level HTTP helper for tests only.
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
                    val item = dto.toDomain() ?: return@forEach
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
        return try {
            val response = api.kitchenItem(itemId)
            if (!response.isSuccessful) {
                val cached = kitchenItemDao.getById(itemId)?.toDomain()
                if (cached != null && response.code() in 500..599) {
                    return Result.Success(cached)
                }
                return Result.Failure(errorMapper.fromHttp(response.code(), response.errorBody()))
            }
            val dto = response.body()
                ?: return Result.Failure(AppError.Unknown("Пустой ответ kitchen/items"))
            val item = dto.toDomain()
                ?: return Result.Failure(AppError.Unknown("Неизвестный статус позиции: ${dto.status}"))
            val station = deviceDao.get()?.kitchenStationCode.orEmpty()
            upsertSinglePreservingDesired(station, item)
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
            val response = api.updateKitchenItemStatus(
                itemId = draft.itemId,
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
            val item = dto.toDomain()
                ?: return Result.Failure(AppError.Unknown("Неизвестный статус позиции: ${dto.status}"))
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
        val desiredById = mutableMapOf<String, String?>()
        for (item in items) {
            desiredById[item.id] = resolvePreservedDesired(item.id, item.status)
        }
        kitchenItemDao.upsertAll(
            items.map { item ->
                KitchenItemEntity(
                    itemId = item.id,
                    orderId = item.orderId,
                    orderNumber = item.orderNumber,
                    productName = item.productName,
                    quantity = item.quantity,
                    comment = item.comment,
                    stationCode = station,
                    serverStatus = item.status.name,
                    localDesiredStatus = desiredById[item.id],
                    createdAt = item.createdAt,
                    updatedAtEpochMs = now,
                    cachedAtEpochMs = now,
                )
            },
        )
    }

    private suspend fun upsertSinglePreservingDesired(station: String, item: KitchenItem) {
        val now = System.currentTimeMillis()
        val desired = resolvePreservedDesired(item.id, item.status)
        kitchenItemDao.upsert(
            KitchenItemEntity(
                itemId = item.id,
                orderId = item.orderId,
                orderNumber = item.orderNumber,
                productName = item.productName,
                quantity = item.quantity,
                comment = item.comment,
                stationCode = station,
                serverStatus = item.status.name,
                localDesiredStatus = desired,
                createdAt = item.createdAt,
                updatedAtEpochMs = now,
                cachedAtEpochMs = now,
            ),
        )
    }

    /**
     * REST/WS refresh must NOT wipe unfinished local kitchen outbox intent.
     */
    private suspend fun resolvePreservedDesired(
        itemId: String,
        serverStatus: KitchenItemStatus,
    ): String? {
        val unfinished = outboxDao.getByEntityId(itemId)
            .filter {
                it.operationType == OutboxOperationType.KITCHEN_ITEM_STATUS &&
                    it.status != OutboxStatus.CONFIRMED &&
                    it.status != OutboxStatus.FAILED_FINAL
            }
            .maxByOrNull { it.createdAtEpochMs }
        if (unfinished == null) return null
        val tip = payloadFactory.fromJson(unfinished.payload)?.status
        // If server already matches tip and op still unfinished (race), keep tip until CONFIRMED.
        return tip ?: kitchenItemDao.getById(itemId)?.localDesiredStatus
    }

    private fun KitchenItemEntity.toDomain(): KitchenItem =
        KitchenItem(
            id = itemId,
            orderId = orderId,
            orderNumber = orderNumber,
            productName = productName,
            quantity = quantity,
            comment = comment,
            status = KitchenItemStatus.parse(serverStatus) ?: KitchenItemStatus.NEW,
            createdAt = createdAt,
        )
}

internal fun KitchenItemDto.toDomain(): KitchenItem? {
    val status = KitchenItemStatus.parse(status) ?: return null
    return KitchenItem(
        id = id,
        orderId = orderId,
        orderNumber = orderNumber,
        productName = productName,
        quantity = quantity,
        comment = comment,
        status = status,
        createdAt = createdAt,
    )
}
