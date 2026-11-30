package ru.vkysno.app.data.repository

import kotlinx.coroutines.CancellationException
import ru.vkysno.app.data.remote.NetworkErrorMapper
import ru.vkysno.app.data.remote.VkysnoApi
import ru.vkysno.app.data.remote.dto.MenuCategoryDto
import ru.vkysno.app.data.remote.dto.MenuProductDto
import ru.vkysno.app.domain.model.MenuCategory
import ru.vkysno.app.domain.model.MenuProduct
import ru.vkysno.app.domain.repository.MenuRepository
import ru.vkysno.app.domain.repository.Result
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class MenuRepositoryImpl @Inject constructor(
    private val api: VkysnoApi,
    private val errorMapper: NetworkErrorMapper,
) : MenuRepository {

    override suspend fun loadMenu(): Result<List<MenuCategory>> {
        return try {
            val response = api.menuSnapshot()
            if (!response.isSuccessful) {
                return Result.Failure(errorMapper.fromHttp(response.code(), response.errorBody()))
            }
            val body = response.body()
                ?: return Result.Failure(ru.vkysno.app.domain.model.AppError.Unknown("Пустой ответ меню"))
            val categories = body.categories
                .filter { it.isActive }
                .map { it.toDomain() }
                .sortedWith(compareBy({ it.sortOrder }, { it.name }))
            Result.Success(categories)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.Failure(errorMapper.fromThrowable(e))
        }
    }
}

private fun MenuCategoryDto.toDomain() = MenuCategory(
    id = id,
    name = name,
    sortOrder = sortOrder,
    products = products
        .map { it.toDomain() }
        .filter { it.isSellable }
        .sortedWith(compareBy({ it.sortOrder }, { it.name })),
)

private fun MenuProductDto.toDomain() = MenuProduct(
    id = id,
    categoryId = categoryId,
    name = name,
    description = description.orEmpty(),
    priceKopecks = price,
    kitchenStationCode = kitchenStationCode,
    sortOrder = sortOrder,
    isActive = isActive,
    isAvailable = isAvailable,
    version = version,
)
