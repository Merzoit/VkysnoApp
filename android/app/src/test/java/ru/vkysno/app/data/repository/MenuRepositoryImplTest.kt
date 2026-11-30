package ru.vkysno.app.data.repository

import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Response
import ru.vkysno.app.data.remote.NetworkErrorMapper
import ru.vkysno.app.data.remote.VkysnoApi
import ru.vkysno.app.data.remote.dto.MenuCategoryDto
import ru.vkysno.app.data.remote.dto.MenuProductDto
import ru.vkysno.app.data.remote.dto.MenuSnapshotResponseDto
import ru.vkysno.app.domain.model.AppError
import ru.vkysno.app.domain.repository.Result
import java.io.IOException

class MenuRepositoryImplTest {

    private val api = mockk<VkysnoApi>()
    private val repo = MenuRepositoryImpl(
        api,
        NetworkErrorMapper(Moshi.Builder().addLast(KotlinJsonAdapterFactory()).build()),
    )

    @Test
    fun `successful load filters unavailable products`() = runTest {
        coEvery { api.menuSnapshot() } returns Response.success(
            MenuSnapshotResponseDto(
                categories = listOf(
                    MenuCategoryDto(
                        id = "c1",
                        name = "Супы",
                        sortOrder = 1,
                        isActive = true,
                        products = listOf(
                            MenuProductDto(
                                id = "p1",
                                categoryId = "c1",
                                name = "Борщ",
                                price = 35000,
                                kitchenStationCode = "HOT",
                                isActive = true,
                                isAvailable = true,
                                version = 1,
                            ),
                            MenuProductDto(
                                id = "p2",
                                categoryId = "c1",
                                name = "Солянка",
                                price = 40000,
                                kitchenStationCode = "HOT",
                                isActive = true,
                                isAvailable = false,
                                version = 1,
                            ),
                        ),
                    ),
                ),
            ),
        )

        val result = repo.loadMenu()
        assertTrue(result is Result.Success)
        val cats = (result as Result.Success).data
        assertEquals(1, cats.single().products.size)
        assertEquals("Борщ", cats.single().products.single().name)
    }

    @Test
    fun `empty menu returns success with empty products`() = runTest {
        coEvery { api.menuSnapshot() } returns Response.success(
            MenuSnapshotResponseDto(categories = emptyList()),
        )
        val result = repo.loadMenu()
        assertTrue(result is Result.Success)
        assertTrue((result as Result.Success).data.isEmpty())
    }

    @Test
    fun `network error maps to failure`() = runTest {
        coEvery { api.menuSnapshot() } throws IOException("offline")
        val result = repo.loadMenu()
        assertTrue(result is Result.Failure)
        assertTrue((result as Result.Failure).error is AppError.Network)
    }
}
