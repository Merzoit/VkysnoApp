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
import ru.vkysno.app.core.database.KitchenItemDao
import ru.vkysno.app.core.database.OutboxDao
import ru.vkysno.app.core.database.RegisteredDeviceDao
import ru.vkysno.app.core.sync.KitchenStatusPayloadFactory
import ru.vkysno.app.core.sync.KitchenTaskOutboxLinker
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
    private val kitchenItemDao = mockk<KitchenItemDao>(relaxed = true)
    private val outboxDao = mockk<OutboxDao>(relaxed = true)
    private val deviceDao = mockk<RegisteredDeviceDao>(relaxed = true)
    private val taskOutboxLinker = mockk<KitchenTaskOutboxLinker>(relaxed = true)
    private val moshi = Moshi.Builder().addLast(KotlinJsonAdapterFactory()).build()
    private val repo = KitchenRepositoryImpl(
        api,
        NetworkErrorMapper(moshi),
        kitchenItemDao,
        outboxDao,
        deviceDao,
        KitchenStatusPayloadFactory(moshi),
        taskOutboxLinker,
    )

    private fun itemDto(
        taskId: String,
        status: String,
        name: String = "Dish",
        orderItemId: String = "oi-$taskId",
        station: String = "HOT",
    ) = KitchenItemDto(
        id = taskId,
        taskId = taskId,
        orderItemId = orderItemId,
        orderId = "ord",
        orderNumber = 10,
        productName = name,
        quantity = 2,
        comment = "note",
        status = status,
        kitchenStationCode = station,
        createdAt = "2026-11-30T12:00:00Z",
    )

    @Test
    fun `loadBoard merges statuses without duplicates`() = runTest {
        coEvery { outboxDao.getByEntityId(any()) } returns emptyList()
        coEvery { kitchenItemDao.getByStation(any()) } returns emptyList()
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
        assertEquals(1, board.items.count { it.id == "a" })
        assertEquals(KitchenItemStatus.CANCELLED, board.items.first { it.id == "a" }.status)
        assertEquals(4, board.items.size)
        coVerify(atLeast = 4) { kitchenItemDao.upsert(any()) }
    }

    @Test
    fun `updateStatus maps body`() = runTest {
        val slot = slot<KitchenStatusUpdateRequestDto>()
        coEvery { api.updateKitchenTaskStatus("item-1", capture(slot)) } returns Response.success(
            itemDto("item-1", "PREPARING"),
        )
        val result = repo.updateStatus(
            KitchenStatusUpdateDraft(
                taskId = "item-1",
                targetStatus = KitchenItemStatus.PREPARING,
                operationId = "op-1",
            ),
        )
        assertTrue(result is Result.Success)
        assertEquals("PREPARING", slot.captured.status)
        assertEquals("op-1", slot.captured.operationId)
    }

    @Test
    fun `network failure maps to AppError`() = runTest {
        coEvery { api.kitchenOrders(any()) } throws IOException("down")
        coEvery { deviceDao.get() } returns null
        val result = repo.loadBoard()
        assertTrue(result is Result.Failure)
        assertTrue((result as Result.Failure).error is AppError.Network || result.error is AppError.ServerUnreachable || result.error is AppError.Timeout)
    }

    @Test
    fun `cancellation propagates`() = runTest {
        coEvery { api.kitchenOrders(any()) } throws CancellationException("x")
        try {
            repo.loadBoard()
            fail("expected cancellation")
        } catch (_: CancellationException) {
        }
    }
}
