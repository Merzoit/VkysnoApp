package ru.vkysno.app.core.sync

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.Response as OkHttpResponse
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import retrofit2.Response
import ru.vkysno.app.core.database.LocalOrderEntity
import ru.vkysno.app.core.database.LocalOrderSyncStatus
import ru.vkysno.app.core.database.OutboxOperationEntity
import ru.vkysno.app.core.database.OutboxOperationType
import ru.vkysno.app.core.database.OutboxStatus
import ru.vkysno.app.core.database.VkysnoDatabase
import ru.vkysno.app.data.remote.NetworkErrorMapper
import ru.vkysno.app.data.remote.VkysnoApi
import ru.vkysno.app.data.remote.dto.ConfirmPaymentRequestDto
import ru.vkysno.app.data.remote.dto.CreateOrderRequestDto
import ru.vkysno.app.data.remote.dto.CreateOrderItemDto
import ru.vkysno.app.data.remote.dto.ClientSnapshotDto
import ru.vkysno.app.data.remote.dto.KitchenItemDto
import ru.vkysno.app.data.remote.dto.KitchenStatusUpdateRequestDto
import ru.vkysno.app.data.remote.dto.OrderDto
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class SyncEngineTest {

    private lateinit var db: VkysnoDatabase
    private val api = mockk<VkysnoApi>()
    private val moshi = Moshi.Builder().addLast(KotlinJsonAdapterFactory()).build()
    private val errorMapper = NetworkErrorMapper(moshi)
    private lateinit var clock: MutableSyncClock
    private lateinit var engine: SyncEngine

    private val createAdapter = moshi.adapter(CreateOrderRequestDto::class.java)
    private val paymentAdapter = moshi.adapter(ConfirmPaymentRequestDto::class.java)
    private val kitchenAdapter = moshi.adapter(KitchenStatusUpdateRequestDto::class.java)

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, VkysnoDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        clock = MutableSyncClock(1_000_000L)
        engine = SyncEngine(
            outboxDao = db.outboxDao(),
            localOrderDao = db.localOrderDao(),
            syncStateDao = db.syncStateDao(),
            httpSender = OutboxHttpSender(api, moshi, errorMapper),
            clock = clock,
        )
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun orderCreate_success_confirmedAndLocalSynced() = runBlocking {
        val payload = createPayload()
        insertLocalOrder()
        insertOutbox(OutboxOperationType.ORDER_CREATE, payload, id = "op-create")

        coEvery { api.createOrder(any()) } returns Response.success(orderDto())

        val result = engine.flush()
        assertEquals(1, result.confirmed)

        val op = db.outboxDao().getById("op-create")!!
        assertEquals(OutboxStatus.CONFIRMED, op.status)
        assertNotNull(op.serverResult)
        assertNull(op.claimedBy)
        assertEquals(payload, op.payload)

        val order = db.localOrderDao().getOrder("ord-1")!!
        assertEquals(LocalOrderSyncStatus.SYNCED, order.syncStatus)
        assertEquals(42L, order.serverNumber)
        assertEquals(70000L, order.serverTotalKopecks)
        assertEquals("UNPAID", order.paymentStatus)
    }

    @Test
    fun payment_waitsForCreateDependency() = runBlocking {
        insertLocalOrder()
        insertOutbox(OutboxOperationType.ORDER_CREATE, createPayload(), id = "op-create")
        insertOutbox(
            type = OutboxOperationType.ORDER_CONFIRM_PAYMENT,
            payload = paymentPayload(),
            id = "op-pay",
            dependsOn = "op-create",
        )

        var paymentCalls = 0
        coEvery { api.createOrder(any()) } returns Response.success(orderDto())
        coEvery { api.confirmPayment(any(), any()) } answers {
            paymentCalls++
            Response.success(orderDto(payment = "PAID"))
        }

        val result = engine.flush()
        assertEquals(2, result.confirmed)
        assertEquals(1, paymentCalls)
        assertEquals(OutboxStatus.CONFIRMED, db.outboxDao().getById("op-pay")!!.status)
        assertEquals("PAID", db.localOrderDao().getOrder("ord-1")!!.paymentStatus)
    }

    @Test
    fun payment_notSentWhenCreateStillPending() = runBlocking {
        insertOutbox(
            type = OutboxOperationType.ORDER_CREATE,
            payload = createPayload(),
            id = "op-create-blocked",
            status = OutboxStatus.RETRY_WAIT,
            nextRetry = clock.nowEpochMs() + 60_000L,
            retryCount = 1,
        )
        insertOutbox(
            type = OutboxOperationType.ORDER_CONFIRM_PAYMENT,
            payload = paymentPayload(),
            id = "op-pay",
            dependsOn = "op-create-blocked",
        )

        engine.flush()
        coVerify(exactly = 0) { api.createOrder(any()) }
        coVerify(exactly = 0) { api.confirmPayment(any(), any()) }
        assertEquals(OutboxStatus.PENDING, db.outboxDao().getById("op-pay")!!.status)
    }

    @Test
    fun kitchenStatus_usesEndpointAndPayload() = runBlocking {
        val payload = kitchenPayload()
        insertOutbox(
            type = OutboxOperationType.KITCHEN_ITEM_STATUS,
            payload = payload,
            id = "op-kit",
            entityId = "item-9",
        )
        val bodySlot = slot<KitchenStatusUpdateRequestDto>()
        coEvery { api.updateKitchenItemStatus("item-9", capture(bodySlot)) } returns Response.success(
            KitchenItemDto(
                id = "item-9",
                orderId = "ord-1",
                orderNumber = 1,
                productName = "Soup",
                quantity = 1,
                status = "PREPARING",
                createdAt = "t",
            ),
        )

        engine.flush()
        assertEquals("PREPARING", bodySlot.captured.status)
        assertEquals("op-kit", bodySlot.captured.operationId)
        assertEquals(OutboxStatus.CONFIRMED, db.outboxDao().getById("op-kit")!!.status)
    }

    @Test
    fun timeout_retriesSameOperationIdAndPayload() = runBlocking {
        val payload = createPayload()
        insertOutbox(OutboxOperationType.ORDER_CREATE, payload, id = "op-to")
        coEvery { api.createOrder(any()) } throws SocketTimeoutException("t")

        engine.flush()
        val op = db.outboxDao().getById("op-to")!!
        assertEquals(OutboxStatus.UNKNOWN_RESULT, op.status)
        assertEquals("op-to", op.operationId)
        assertEquals(payload, op.payload)
        assertEquals("hash-create", op.payloadHash)
        assertEquals(1, op.retryCount)
        assertTrue(op.nextRetryAtEpochMs!! > clock.nowEpochMs())
    }

    @Test
    fun http5xx_setsRetryWaitAndNextRetryAt() = runBlocking {
        insertOutbox(OutboxOperationType.ORDER_CREATE, createPayload(), id = "op-5xx")
        coEvery { api.createOrder(any()) } returns Response.error(
            503,
            """{"error":{"code":"X","message":"down"}}""".toResponseBody("application/json".toMediaType()),
        )
        engine.flush()
        val op = db.outboxDao().getById("op-5xx")!!
        assertEquals(OutboxStatus.RETRY_WAIT, op.status)
        assertEquals(clock.nowEpochMs() + 2_000L, op.nextRetryAtEpochMs)
    }

    @Test
    fun http429_usesRetryAfterHeader() = runBlocking {
        insertOutbox(OutboxOperationType.ORDER_CREATE, createPayload(), id = "op-429")
        val raw = OkHttpResponse.Builder()
            .request(Request.Builder().url("http://localhost/").build())
            .protocol(Protocol.HTTP_1_1)
            .code(429)
            .message("Too Many")
            .header("Retry-After", "45")
            .body("""{"detail":"slow"}""".toResponseBody("application/json".toMediaType()))
            .build()
        coEvery { api.createOrder(any()) } returns Response.error(
            """{"detail":"slow"}""".toResponseBody("application/json".toMediaType()),
            raw,
        )
        engine.flush()
        val op = db.outboxDao().getById("op-429")!!
        assertEquals(OutboxStatus.RETRY_WAIT, op.status)
        assertEquals(clock.nowEpochMs() + 45_000L, op.nextRetryAtEpochMs)
    }

    @Test
    fun http401_stopsFlushAndKeepsOutbox() = runBlocking {
        insertOutbox(OutboxOperationType.ORDER_CREATE, createPayload(), id = "op-a")
        insertOutbox(
            OutboxOperationType.KITCHEN_ITEM_STATUS,
            kitchenPayload(),
            id = "op-b",
            entityId = "item-1",
        )
        coEvery { api.createOrder(any()) } returns Response.error(
            401,
            "{}".toResponseBody("application/json".toMediaType()),
        )

        val result = engine.flush()
        assertEquals(SyncResult.StopReason.AuthFailure, result.stoppedReason)
        coVerify(exactly = 0) { api.updateKitchenItemStatus(any(), any()) }
        assertEquals(OutboxStatus.RETRY_WAIT, db.outboxDao().getById("op-a")!!.status)
        assertEquals(OutboxStatus.PENDING, db.outboxDao().getById("op-b")!!.status)
    }

    @Test
    fun priceConflict_marksConflictWithoutSilentPriceAccept() = runBlocking {
        insertLocalOrder()
        insertOutbox(OutboxOperationType.ORDER_CREATE, createPayload(), id = "op-pc")
        coEvery { api.createOrder(any()) } returns conflict("PRICE_CONFLICT")
        engine.flush()
        assertEquals(OutboxStatus.CONFLICT, db.outboxDao().getById("op-pc")!!.status)
        assertEquals(LocalOrderSyncStatus.CONFLICT, db.localOrderDao().getOrder("ord-1")!!.syncStatus)
        assertEquals(35000L, db.localOrderDao().getOrder("ord-1")!!.previewTotalKopecks)
    }

    @Test
    fun menuVersionStale_marksConflict() = runBlocking {
        insertLocalOrder()
        insertOutbox(OutboxOperationType.ORDER_CREATE, createPayload(), id = "op-mv")
        coEvery { api.createOrder(any()) } returns conflict("MENU_VERSION_STALE")
        engine.flush()
        assertEquals(OutboxStatus.CONFLICT, db.outboxDao().getById("op-mv")!!.status)
        assertEquals(LocalOrderSyncStatus.CONFLICT, db.localOrderDao().getOrder("ord-1")!!.syncStatus)
    }

    @Test
    fun idempotencyConflict_marksConflict() = runBlocking {
        insertOutbox(OutboxOperationType.ORDER_CREATE, createPayload(), id = "op-ic")
        coEvery { api.createOrder(any()) } returns conflict("IDEMPOTENCY_CONFLICT")
        engine.flush()
        assertEquals(OutboxStatus.CONFLICT, db.outboxDao().getById("op-ic")!!.status)
        assertEquals("op-ic", db.outboxDao().getById("op-ic")!!.operationId)
    }

    @Test
    fun kitchenOrderStateError_noInfiniteRetry() = runBlocking {
        insertOutbox(
            OutboxOperationType.KITCHEN_ITEM_STATUS,
            kitchenPayload(),
            id = "op-ose",
            entityId = "item-1",
        )
        coEvery { api.updateKitchenItemStatus(any(), any()) } returns conflict("ORDER_STATE_ERROR")
        engine.flush()
        val op = db.outboxDao().getById("op-ose")!!
        assertEquals(OutboxStatus.CONFLICT, op.status)
        assertNull(op.nextRetryAtEpochMs)
    }

    @Test
    fun futureNextRetry_skipsHttp() = runBlocking {
        insertOutbox(
            type = OutboxOperationType.ORDER_CREATE,
            payload = createPayload(),
            id = "op-later",
            status = OutboxStatus.RETRY_WAIT,
            nextRetry = clock.nowEpochMs() + 60_000L,
            retryCount = 2,
        )
        engine.flush()
        coVerify(exactly = 0) { api.createOrder(any()) }
    }

    @Test
    fun staleInProgress_recoveredToUnknownWithoutChangingPayload() = runBlocking {
        val payload = createPayload()
        db.outboxDao().insert(
            OutboxOperationEntity(
                operationId = "op-stale",
                deviceId = "dev",
                operationType = OutboxOperationType.ORDER_CREATE,
                entityId = "ord-1",
                payload = payload,
                payloadHash = "hash-create",
                createdAtEpochMs = 1L,
                status = OutboxStatus.IN_PROGRESS,
                claimedAtEpochMs = clock.nowEpochMs() - 120_000L,
                claimedBy = "dead",
                leaseUntilEpochMs = clock.nowEpochMs() - 1_000L,
            ),
        )
        // After recovery the op becomes ready; identical retry must keep payload.
        coEvery { api.createOrder(any()) } returns Response.success(orderDto())
        val result = engine.flush()
        assertEquals(1, result.recoveredStale)
        val op = db.outboxDao().getById("op-stale")!!
        assertEquals(OutboxStatus.CONFIRMED, op.status)
        assertEquals(payload, op.payload)
        assertEquals("hash-create", op.payloadHash)
        assertEquals("op-stale", op.operationId)
        assertNull(op.claimedBy)
    }

    @Test
    fun concurrentFlush_noParallelHttp() = runTest {
        insertOutbox(OutboxOperationType.ORDER_CREATE, createPayload(), id = "op-c1")
        val inFlight = AtomicInteger(0)
        val maxInFlight = AtomicInteger(0)
        val release = CompletableDeferred<Unit>()

        coEvery { api.createOrder(any()) } coAnswers {
            val cur = inFlight.incrementAndGet()
            maxInFlight.updateAndGet { maxOf(it, cur) }
            release.await()
            inFlight.decrementAndGet()
            Response.success(orderDto())
        }

        val a = async { engine.flush() }
        delay(50)
        val b = async { engine.flush() }
        delay(50)
        release.complete(Unit)
        a.await()
        b.await()
        assertEquals(1, maxInFlight.get())
    }

    @Test
    fun independentOps_sentSequentially() = runBlocking {
        insertOutbox(OutboxOperationType.ORDER_CREATE, createPayload(), id = "op-1", entityId = "ord-1")
        insertOutbox(
            OutboxOperationType.KITCHEN_ITEM_STATUS,
            kitchenPayload(),
            id = "op-2",
            entityId = "item-1",
        )
        val order = mutableListOf<String>()
        coEvery { api.createOrder(any()) } answers {
            order += "create"
            Response.success(orderDto())
        }
        coEvery { api.updateKitchenItemStatus(any(), any()) } answers {
            order += "kitchen"
            Response.success(
                KitchenItemDto("item-1", "ord-1", 1, "X", 1, "", "PREPARING", "t"),
            )
        }
        engine.flush()
        assertEquals(listOf("create", "kitchen"), order)
    }

    @Test
    fun cancellation_propagatesAndLeavesRecoverableOp() = runBlocking {
        insertOutbox(OutboxOperationType.ORDER_CREATE, createPayload(), id = "op-cancel")
        coEvery { api.createOrder(any()) } throws CancellationException("boom")
        try {
            engine.flush()
            fail("expected cancellation")
        } catch (_: CancellationException) {
        }
        val op = db.outboxDao().getById("op-cancel")!!
        assertEquals(OutboxStatus.UNKNOWN_RESULT, op.status)
        assertEquals("op-cancel", op.operationId)
        assertEquals(createPayload(), op.payload)
    }

    @Test
    fun failedCreate_doesNotSendDependentPayment() = runBlocking {
        insertOutbox(OutboxOperationType.ORDER_CREATE, createPayload(), id = "op-create")
        insertOutbox(
            OutboxOperationType.ORDER_CONFIRM_PAYMENT,
            paymentPayload(),
            id = "op-pay",
            dependsOn = "op-create",
        )
        coEvery { api.createOrder(any()) } returns conflict("PRICE_CONFLICT")
        engine.flush()
        coVerify(exactly = 0) { api.confirmPayment(any(), any()) }
        assertEquals(OutboxStatus.PENDING, db.outboxDao().getById("op-pay")!!.status)
    }

    @Test
    fun tryClaim_secondCallerLoses() = runBlocking {
        insertOutbox(OutboxOperationType.ORDER_CREATE, createPayload(), id = "op-race")
        val dao = db.outboxDao()
        val now = clock.nowEpochMs()
        val a = dao.tryClaim("op-race", now, "w1", now + 60_000)
        val b = dao.tryClaim("op-race", now, "w2", now + 60_000)
        assertNotNull(a)
        assertNull(b)
        assertEquals("w1", a!!.claimedBy)
    }

    // --- helpers ---

    private fun createPayload(): String {
        val dto = CreateOrderRequestDto(
            operationId = "op-create",
            id = "ord-1",
            comment = "",
            clientCreatedAt = "2026-11-30T12:00:00Z",
            menuVersion = 3,
            items = listOf(
                CreateOrderItemDto(
                    id = "item-1",
                    productId = "prod-1",
                    quantity = 1,
                    comment = "",
                    clientSnapshot = ClientSnapshotDto(
                        productName = "Burger",
                        unitPrice = 35000,
                        kitchenStationCode = "HOT",
                        menuVersion = 3,
                    ),
                ),
            ),
        )
        return createAdapter.toJson(dto)
    }

    private fun paymentPayload(): String =
        paymentAdapter.toJson(
            ConfirmPaymentRequestDto(
                operationId = "op-pay",
                paymentMethod = "CASH_EXTERNAL",
                paymentReference = "r1",
                paidAt = "2026-11-30T12:05:00Z",
            ),
        )

    private fun kitchenPayload(): String =
        kitchenAdapter.toJson(
            KitchenStatusUpdateRequestDto(status = "PREPARING", operationId = "op-kit"),
        )

    private fun orderDto(payment: String = "UNPAID") = OrderDto(
        id = "ord-1",
        number = 42,
        paymentStatus = payment,
        cookingStatus = "NEW",
        subtotal = 70000,
        total = 70000,
    )

    private fun <T> conflict(code: String): Response<T> =
        Response.error(
            409,
            """{"error":{"code":"$code","message":"$code"}}"""
                .toResponseBody("application/json".toMediaType()),
        )

    private suspend fun insertLocalOrder() {
        db.localOrderDao().insertOrder(
            LocalOrderEntity(
                orderUuid = "ord-1",
                serverNumber = null,
                syncStatus = LocalOrderSyncStatus.PENDING_SYNC,
                paymentStatus = "UNPAID",
                previewTotalKopecks = 35000,
                serverTotalKopecks = null,
                menuVersion = 3,
                clientCreatedAt = "2026-11-30T12:00:00Z",
                createOperationId = "op-create",
                createPayloadHash = "hash-create",
                createdAtEpochMs = 1L,
                updatedAtEpochMs = 1L,
            ),
        )
    }

    private suspend fun insertOutbox(
        type: OutboxOperationType,
        payload: String,
        id: String,
        entityId: String = "ord-1",
        dependsOn: String? = null,
        status: OutboxStatus = OutboxStatus.PENDING,
        nextRetry: Long? = null,
        retryCount: Int = 0,
    ) {
        db.outboxDao().insert(
            OutboxOperationEntity(
                operationId = id,
                deviceId = "dev-1",
                operationType = type,
                entityId = entityId,
                payload = payload,
                payloadHash = when (type) {
                    OutboxOperationType.ORDER_CREATE -> "hash-create"
                    OutboxOperationType.ORDER_CONFIRM_PAYMENT -> "hash-pay"
                    OutboxOperationType.KITCHEN_ITEM_STATUS -> "hash-kit"
                },
                createdAtEpochMs = when (id) {
                    "op-1", "op-create", "op-a", "op-create-missing" -> 1L
                    "op-2", "op-pay", "op-b" -> 2L
                    else -> 1L
                },
                retryCount = retryCount,
                nextRetryAtEpochMs = nextRetry,
                status = status,
                dependsOnOperationId = dependsOn,
            ),
        )
    }

    private class MutableSyncClock(private var now: Long) : SyncClock {
        override fun nowEpochMs(): Long = now
        fun advance(ms: Long) {
            now += ms
        }
    }
}
