package ru.vkysno.app.data.repository

import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import retrofit2.Response
import ru.vkysno.app.data.remote.NetworkErrorMapper
import ru.vkysno.app.data.remote.VkysnoApi
import ru.vkysno.app.data.remote.dto.KitchenItemDto
import ru.vkysno.app.data.remote.dto.KitchenOrdersResponseDto
import ru.vkysno.app.data.remote.dto.KitchenStatusUpdateRequestDto
import ru.vkysno.app.domain.model.AppError
import ru.vkysno.app.domain.model.KitchenItemStatus
import ru.vkysno.app.domain.model.KitchenStatusUpdateDraft
import ru.vkysno.app.domain.repository.Result
import java.io.IOException

class KitchenRepositoryImplTest {

    private val api = mockk<VkysnoApi>()
    private val repo = KitchenRepositoryImpl(
        api,
        NetworkErrorMapper(Moshi.Builder().addLast(KotlinJsonAdapterFactory()).build()),
    )

    private fun itemDto(
        id: String,
        status: String,
        name: String = "Dish",
    ) = KitchenItemDto(
        id = id,
        orderId = "ord",
        orderNumber = 10,
        productName = name,
        quantity = 2,
        comment = "note",
        status = status,
        createdAt = "2026-11-30T12:00:00Z",
    )

    @Test
    fun `loadBoard merges statuses without duplicates`() = runTest {
        coEvery { api.kitchenOrders(null) } returns Response.success(
            KitchenOrdersResponseDto(
                station = "HOT",
                items = listOf(itemDto("a", "NEW"), itemDto("b", "PREPARING")),
            ),
        )
        coEvery { api.kitchenOrders("READY") } returns Response.success(
            KitchenOrdersResponseDto(station = "HOT", items = listOf(itemDto("c", "READY"))),
        )
        coEvery { api.kitchenOrders("CANCELLED") } returns Response.success(
            KitchenOrdersResponseDto(
                station = "HOT",
                items = listOf(itemDto("a", "CANCELLED"), itemDto("d", "CANCELLED")),
            ),
        )
        val result = repo.loadBoard()
        assertTrue(result is Result.Success)
        val board = (result as Result.Success).data
        assertEquals("HOT", board.stationCode)
        // "a" last write from CANCELLED wins in LinkedHashMap iteration order of merge
        assertEquals(1, board.items.count { it.id == "a" })
        assertEquals(KitchenItemStatus.CANCELLED, board.items.first { it.id == "a" }.status)
        assertEquals(4, board.items.size)
        assertTrue(board.newItems.isEmpty() || board.newItems.none { it.id == "a" })
    }

    @Test
    fun `empty board`() = runTest {
        coEvery { api.kitchenOrders(any()) } returns Response.success(
            KitchenOrdersResponseDto(station = "COLD", items = emptyList()),
        )
        val result = repo.loadBoard()
        assertTrue(result is Result.Success)
        assertTrue((result as Result.Success).data.items.isEmpty())
    }

    @Test
    fun `status update sends operation id and no optimistic local state`() = runTest {
        val body = slot<KitchenStatusUpdateRequestDto>()
        coEvery { api.updateKitchenItemStatus("item-1", capture(body)) } returns Response.success(
            itemDto("item-1", "PREPARING"),
        )
        val result = repo.updateStatus(
            KitchenStatusUpdateDraft("item-1", KitchenItemStatus.PREPARING, "op-fixed"),
        )
        assertTrue(result is Result.Success)
        assertEquals("PREPARING", body.captured.status)
        assertEquals("op-fixed", body.captured.operationId)
        assertEquals(KitchenItemStatus.PREPARING, (result as Result.Success).data.status)
    }

    @Test
    fun `retry uses identical payload`() = runTest {
        val bodies = mutableListOf<KitchenStatusUpdateRequestDto>()
        coEvery { api.updateKitchenItemStatus(any(), capture(bodies)) } returns Response.success(
            itemDto("item-1", "READY"),
        )
        val draft = KitchenStatusUpdateDraft("item-1", KitchenItemStatus.READY, "same-op")
        repo.updateStatus(draft)
        repo.updateStatus(draft)
        assertEquals(2, bodies.size)
        assertEquals(bodies[0], bodies[1])
    }

    @Test
    fun `conflict maps to Conflict`() = runTest {
        val err = """{"error":{"code":"ORDER_STATE_ERROR","message":"bad"}}"""
            .toResponseBody("application/json".toMediaType())
        coEvery { api.updateKitchenItemStatus(any(), any()) } returns Response.error(409, err)
        val result = repo.updateStatus(
            KitchenStatusUpdateDraft("i", KitchenItemStatus.READY, "op"),
        )
        assertTrue(result is Result.Failure)
        assertTrue((result as Result.Failure).error is AppError.Conflict)
    }

    @Test
    fun `network failure`() = runTest {
        coEvery { api.kitchenOrders(any()) } throws IOException("down")
        val result = repo.loadBoard()
        assertTrue(result is Result.Failure)
        assertTrue((result as Result.Failure).error is AppError.Network)
    }

    @Test
    fun `cancellation propagates on update`() = runTest {
        coEvery { api.updateKitchenItemStatus(any(), any()) } throws CancellationException("x")
        try {
            repo.updateStatus(KitchenStatusUpdateDraft("i", KitchenItemStatus.PREPARING, "op"))
            fail("expected cancel")
        } catch (_: CancellationException) {
        }
    }

    @Test
    fun `cancellation propagates on load`() = runTest {
        coEvery { api.kitchenOrders(any()) } throws CancellationException("x")
        try {
            repo.loadBoard()
            fail("expected cancel")
        } catch (_: CancellationException) {
        }
    }

    @Test
    fun `getItem refresh after conflict path`() = runTest {
        coEvery { api.kitchenItem("item-1") } returns Response.success(itemDto("item-1", "NEW"))
        val result = repo.getItem("item-1")
        assertTrue(result is Result.Success)
        assertEquals(KitchenItemStatus.NEW, (result as Result.Success).data.status)
        coVerify(exactly = 1) { api.kitchenItem("item-1") }
    }
}
