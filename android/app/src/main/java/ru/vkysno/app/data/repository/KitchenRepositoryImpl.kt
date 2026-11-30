package ru.vkysno.app.data.repository

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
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

@Singleton
class KitchenRepositoryImpl @Inject constructor(
    private val api: VkysnoApi,
    private val errorMapper: NetworkErrorMapper,
) : KitchenRepository {

    override suspend fun loadBoard(): Result<KitchenBoard> {
        return try {
            coroutineScope {
                val activeDeferred = async { api.kitchenOrders(status = null) }
                val readyDeferred = async { api.kitchenOrders(status = "READY") }
                val cancelledDeferred = async { api.kitchenOrders(status = "CANCELLED") }

                val activeResp = activeDeferred.await()
                if (!activeResp.isSuccessful) {
                    return@coroutineScope Result.Failure(
                        errorMapper.fromHttp(activeResp.code(), activeResp.errorBody()),
                    )
                }
                val readyResp = readyDeferred.await()
                if (!readyResp.isSuccessful) {
                    return@coroutineScope Result.Failure(
                        errorMapper.fromHttp(readyResp.code(), readyResp.errorBody()),
                    )
                }
                val cancelledResp = cancelledDeferred.await()
                if (!cancelledResp.isSuccessful) {
                    return@coroutineScope Result.Failure(
                        errorMapper.fromHttp(cancelledResp.code(), cancelledResp.errorBody()),
                    )
                }

                val activeBody = activeResp.body()
                    ?: return@coroutineScope Result.Failure(AppError.Unknown("Пустой ответ kitchen/orders"))
                val readyBody = readyResp.body()
                    ?: return@coroutineScope Result.Failure(AppError.Unknown("Пустой ответ kitchen/orders READY"))
                val cancelledBody = cancelledResp.body()
                    ?: return@coroutineScope Result.Failure(AppError.Unknown("Пустой ответ kitchen/orders CANCELLED"))

                val merged = LinkedHashMap<String, KitchenItem>()
                (activeBody.items + readyBody.items + cancelledBody.items).forEach { dto ->
                    val item = dto.toDomain() ?: return@forEach
                    merged[item.id] = item
                }
                Result.Success(
                    KitchenBoard(
                        stationCode = activeBody.station,
                        items = merged.values.sortedWith(
                            compareBy<KitchenItem> { it.createdAt }.thenBy { it.id },
                        ),
                    ),
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.Failure(errorMapper.fromThrowable(e))
        }
    }

    override suspend fun getItem(itemId: String): Result<KitchenItem> {
        return try {
            val response = api.kitchenItem(itemId)
            if (!response.isSuccessful) {
                return Result.Failure(errorMapper.fromHttp(response.code(), response.errorBody()))
            }
            val dto = response.body()
                ?: return Result.Failure(AppError.Unknown("Пустой ответ kitchen/items"))
            val item = dto.toDomain()
                ?: return Result.Failure(AppError.Unknown("Неизвестный статус позиции: ${dto.status}"))
            Result.Success(item)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.Failure(errorMapper.fromThrowable(e))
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
