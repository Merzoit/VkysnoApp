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
import ru.vkysno.app.data.remote.dto.ConfirmPaymentRequestDto
import ru.vkysno.app.data.remote.dto.CreateOrderRequestDto
import ru.vkysno.app.data.remote.dto.OrderDto
import ru.vkysno.app.domain.model.AppError
import ru.vkysno.app.domain.model.ConfirmPaymentDraft
import ru.vkysno.app.domain.model.CreateOrderDraft
import ru.vkysno.app.domain.model.CreateOrderItemDraft
import ru.vkysno.app.domain.repository.Result
import java.io.IOException

class OrderRepositoryImplTest {

    private val api = mockk<VkysnoApi>()
    private val repo = OrderRepositoryImpl(
        api,
        NetworkErrorMapper(Moshi.Builder().addLast(KotlinJsonAdapterFactory()).build()),
    )

    private fun draft(
        op: String = "op-1",
        orderId: String = "ord-1",
        clientCreatedAt: String = "2026-11-30T12:00:00Z",
    ) = CreateOrderDraft(
        orderId = orderId,
        operationId = op,
        clientCreatedAt = clientCreatedAt,
        menuVersion = 3,
        comment = "",
        items = listOf(
            CreateOrderItemDraft(
                itemId = "item-1",
                productId = "prod-1",
                quantity = 2,
                comment = "",
                productName = "Борщ",
                unitPriceKopecks = 35000,
                kitchenStationCode = "HOT",
                menuVersion = 3,
            ),
        ),
    )

    private fun paymentDraft(
        op: String = "pay-op",
        paidAt: String = "2026-11-30T12:05:00Z",
    ) = ConfirmPaymentDraft(
        orderId = "ord-1",
        operationId = op,
        paymentMethod = "CASH_EXTERNAL",
        paymentReference = "r1",
        paidAt = paidAt,
    )

    private fun orderDto(payment: String = "UNPAID") = OrderDto(
        id = "ord-1",
        number = 42,
        paymentStatus = payment,
        cookingStatus = "NEW",
        subtotal = 70000,
        total = 70000,
    )

    @Test
    fun `successful create returns order`() = runTest {
        coEvery { api.createOrder(any()) } returns Response.success(orderDto())
        val result = repo.createOrder(draft())
        assertTrue(result is Result.Success)
        assertEquals(42L, (result as Result.Success).data.number)
    }

    @Test
    fun `replay uses same operation id and client_created_at payload`() = runTest {
        val bodies = mutableListOf<CreateOrderRequestDto>()
        coEvery { api.createOrder(capture(bodies)) } returns Response.success(orderDto())
        val d = draft(op = "same-op", clientCreatedAt = "2026-11-30T12:00:00Z")
        repo.createOrder(d)
        repo.createOrder(d)
        assertEquals(2, bodies.size)
        assertEquals(bodies[0], bodies[1])
        assertEquals("same-op", bodies[0].operationId)
        assertEquals("2026-11-30T12:00:00Z", bodies[0].clientCreatedAt)
        coVerify(exactly = 2) { api.createOrder(any()) }
    }

    @Test
    fun `create uses draft clientCreatedAt not a fresh timestamp`() = runTest {
        val slot = slot<CreateOrderRequestDto>()
        coEvery { api.createOrder(capture(slot)) } returns Response.success(orderDto())
        repo.createOrder(draft(clientCreatedAt = "fixed-created-at"))
        assertEquals("fixed-created-at", slot.captured.clientCreatedAt)
    }

    @Test
    fun `http 409 maps to Conflict`() = runTest {
        val body = """{"error":{"code":"IDEMPOTENCY_CONFLICT","message":"conflict"}}"""
            .toResponseBody("application/json".toMediaType())
        coEvery { api.createOrder(any()) } returns Response.error(409, body)
        val result = repo.createOrder(draft())
        assertTrue(result is Result.Failure)
        val err = (result as Result.Failure).error
        assertTrue(err is AppError.Conflict)
        assertEquals("IDEMPOTENCY_CONFLICT", (err as AppError.Conflict).code)
    }

    @Test
    fun `network failure returns Failure`() = runTest {
        coEvery { api.createOrder(any()) } throws IOException("down")
        val result = repo.createOrder(draft())
        assertTrue(result is Result.Failure)
        assertTrue((result as Result.Failure).error is AppError.Network)
    }

    @Test
    fun `create propagates cancellation`() = runTest {
        coEvery { api.createOrder(any()) } throws CancellationException("cancelled")
        try {
            repo.createOrder(draft())
            fail("expected CancellationException")
        } catch (_: CancellationException) {
        }
    }

    @Test
    fun `payment success and refusal`() = runTest {
        coEvery { api.confirmPayment(any(), any()) } returns Response.success(orderDto("PAID"))
        val ok = repo.confirmPayment(paymentDraft())
        assertTrue(ok is Result.Success)
        assertEquals("PAID", (ok as Result.Success).data.paymentStatus)

        val body = """{"error":{"code":"ORDER_STATE","message":"bad state"}}"""
            .toResponseBody("application/json".toMediaType())
        coEvery { api.confirmPayment(any(), any()) } returns Response.error(400, body)
        val fail = repo.confirmPayment(paymentDraft())
        assertTrue(fail is Result.Failure)
    }

    @Test
    fun `payment retry reuses identical payload including paid_at`() = runTest {
        val bodies = mutableListOf<ConfirmPaymentRequestDto>()
        coEvery { api.confirmPayment(any(), capture(bodies)) } returns Response.success(orderDto("PAID"))
        val d = paymentDraft(op = "pay-same", paidAt = "2026-11-30T12:05:00Z")
        repo.confirmPayment(d)
        repo.confirmPayment(d)
        assertEquals(2, bodies.size)
        assertEquals(bodies[0], bodies[1])
        assertEquals("pay-same", bodies[0].operationId)
        assertEquals("2026-11-30T12:05:00Z", bodies[0].paidAt)
    }

    @Test
    fun `payment uses draft paidAt not a fresh timestamp`() = runTest {
        val slot = slot<ConfirmPaymentRequestDto>()
        coEvery { api.confirmPayment(any(), capture(slot)) } returns Response.success(orderDto("PAID"))
        repo.confirmPayment(paymentDraft(paidAt = "fixed-paid-at"))
        assertEquals("fixed-paid-at", slot.captured.paidAt)
    }

    @Test
    fun `payment propagates cancellation`() = runTest {
        coEvery { api.confirmPayment(any(), any()) } throws CancellationException("cancelled")
        try {
            repo.confirmPayment(paymentDraft())
            fail("expected CancellationException")
        } catch (_: CancellationException) {
        }
    }
}
