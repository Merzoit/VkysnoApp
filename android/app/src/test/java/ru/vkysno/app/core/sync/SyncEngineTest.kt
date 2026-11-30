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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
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
import ru.vkysno.app.core.database.KitchenItemEntity
import ru.vkysno.app.core.database.LocalOrderEntity
import ru.vkysno.app.core.database.LocalOrderSyncStatus
import ru.vkysno.app.core.database.OutboxOperationEntity
import ru.vkysno.app.core.database.OutboxOperationType
import ru.vkysno.app.core.database.OutboxStatus
import ru.vkysno.app.core.database.OutboxTargetKind
import ru.vkysno.app.core.database.VkysnoDatabase
import ru.vkysno.app.data.remote.NetworkErrorMapper
import ru.vkysno.app.data.remote.VkysnoApi
import ru.vkysno.app.data.remote.dto.ClientSnapshotDto
import ru.vkysno.app.data.remote.dto.ConfirmPaymentRequestDto
import ru.vkysno.app.data.remote.dto.CreateOrderItemDto
import ru.vkysno.app.data.remote.dto.CreateOrderRequestDto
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
            database = db,
            outboxDao = db.outboxDao(),
            localOrderDao = db.localOrderDao(),
            kitchenItemDao = db.kitchenItemDao(),
            deviceDao = db.registeredDeviceDao(),
            syncStateDao = db.syncStateDao(),
            httpSender = OutboxHttpSender(api, moshi, errorMapper),
            kitchenPayloadFactory = KitchenStatusPayloadFactory(moshi),
            taskOutboxLinker = KitchenTaskOutboxLinker(db.outboxDao(), db.kitchenItemDao()),
            clock = clock,
        )
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun orderCreate_success_confirmedAndLocalSynced() = runBlocking {
        val payload = createPayload("op-create")
        insertLocalOrder(createOpId = "op-create")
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
        insertLocalOrder(createOpId = "op-create")
        insertOutbox(OutboxOperationType.ORDER_CREATE, createPayload("op-create"), id = "op-create")
        insertOutbox(
            type = OutboxOperationType.ORDER_CONFIRM_PAYMENT,
            payload = paymentPayload("op-pay"),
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
            payload = createPayload("op-create-blocked"),
            id = "op-create-blocked",
            status = OutboxStatus.RETRY_WAIT,
            nextRetry = clock.nowEpochMs() + 60_000L,
            retryCount = 1,
        )
        insertOutbox(
            type = OutboxOperationType.ORDER_CONFIRM_PAYMENT,
            payload = paymentPayload("op-pay"),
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
        insertKitchenCache(taskId = "item-9")
        val payload = kitchenPayload("op-kit")
        insertOutbox(
            type = OutboxOperationType.KITCHEN_ITEM_STATUS,
            payload = payload,
            id = "op-kit",
            entityId = "item-9",
            targetKind = OutboxTargetKind.KITCHEN_TASK,
        )
        val bodySlot = slot<KitchenStatusUpdateRequestDto>()
        coEvery { api.updateKitchenTaskStatus("item-9", capture(bodySlot)) } returns Response.success(
            kitchenTaskDto(taskId = "item-9", status = "PREPARING"),
        )

        engine.flush()
        assertEquals("PREPARING", bodySlot.captured.status)
        assertEquals("op-kit", bodySlot.captured.operationId)
        assertEquals(OutboxStatus.CONFIRMED, db.outboxDao().getById("op-kit")!!.status)
    }

    @Test
    fun timeout_retriesSameOperationIdAndPayload() = runBlocking {
        val payload = createPayload("op-to")
        insertOutbox(OutboxOperationType.ORDER_CREATE, payload, id = "op-to")
        coEvery { api.createOrder(any()) } throws SocketTimeoutException("t")

        engine.flush()
        val op = db.outboxDao().getById("op-to")!!
        assertEquals(OutboxStatus.UNKNOWN_RESULT, op.status)
        assertEquals("op-to", op.operationId)
        assertEquals(payload, op.payload)
        assertEquals(OutboxPayloadHasher.sha256Hex(payload), op.payloadHash)
        assertEquals(1, op.retryCount)
        assertTrue(op.nextRetryAtEpochMs!! > clock.nowEpochMs())
    }

    @Test
    fun http5xx_setsRetryWaitAndNextRetryAt() = runBlocking {
        insertOutbox(OutboxOperationType.ORDER_CREATE, createPayload("op-5xx"), id = "op-5xx")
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
        insertOutbox(OutboxOperationType.ORDER_CREATE, createPayload("op-429"), id = "op-429")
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
        insertOutbox(OutboxOperationType.ORDER_CREATE, createPayload("op-a"), id = "op-a")
        insertOutbox(
            OutboxOperationType.KITCHEN_ITEM_STATUS,
            kitchenPayload("op-b"),
            id = "op-b",
            entityId = "item-1",
            targetKind = OutboxTargetKind.KITCHEN_TASK,
        )
        coEvery { api.createOrder(any()) } returns Response.error(
            401,
            "{}".toResponseBody("application/json".toMediaType()),
        )

        val result = engine.flush()
        assertEquals(SyncResult.StopReason.AuthFailure, result.stoppedReason)
        coVerify(exactly = 0) { api.updateKitchenTaskStatus(any(), any()) }
        assertEquals(OutboxStatus.RETRY_WAIT, db.outboxDao().getById("op-a")!!.status)
        assertEquals(OutboxStatus.PENDING, db.outboxDao().getById("op-b")!!.status)
    }

    @Test
    fun priceConflict_marksConflictWithoutSilentPriceAccept() = runBlocking {
        insertLocalOrder(createOpId = "op-pc")
        insertOutbox(OutboxOperationType.ORDER_CREATE, createPayload("op-pc"), id = "op-pc")
        coEvery { api.createOrder(any()) } returns conflict("PRICE_CONFLICT")
        engine.flush()
        assertEquals(OutboxStatus.CONFLICT, db.outboxDao().getById("op-pc")!!.status)
        assertEquals(LocalOrderSyncStatus.CONFLICT, db.localOrderDao().getOrder("ord-1")!!.syncStatus)
        assertEquals(35000L, db.localOrderDao().getOrder("ord-1")!!.previewTotalKopecks)
    }

    @Test
    fun menuVersionStale_marksConflict() = runBlocking {
        insertLocalOrder(createOpId = "op-mv")
        insertOutbox(OutboxOperationType.ORDER_CREATE, createPayload("op-mv"), id = "op-mv")
        coEvery { api.createOrder(any()) } returns conflict("MENU_VERSION_STALE")
        engine.flush()
        assertEquals(OutboxStatus.CONFLICT, db.outboxDao().getById("op-mv")!!.status)
        assertEquals(LocalOrderSyncStatus.CONFLICT, db.localOrderDao().getOrder("ord-1")!!.syncStatus)
    }

    @Test
    fun idempotencyConflict_marksConflictOnOutboxAndLocalOrder() = runBlocking {
        insertLocalOrder(createOpId = "op-ic")
        insertOutbox(OutboxOperationType.ORDER_CREATE, createPayload("op-ic"), id = "op-ic")
        coEvery { api.createOrder(any()) } returns conflict("IDEMPOTENCY_CONFLICT")
        engine.flush()
        assertEquals(OutboxStatus.CONFLICT, db.outboxDao().getById("op-ic")!!.status)
        assertEquals("op-ic", db.outboxDao().getById("op-ic")!!.operationId)
        assertEquals(LocalOrderSyncStatus.CONFLICT, db.localOrderDao().getOrder("ord-1")!!.syncStatus)
    }

    @Test
    fun kitchenOrderStateError_noInfiniteRetry() = runBlocking {
        insertKitchenCache(taskId = "item-1")
        insertOutbox(
            OutboxOperationType.KITCHEN_ITEM_STATUS,
            kitchenPayload("op-ose"),
            id = "op-ose",
            entityId = "item-1",
            targetKind = OutboxTargetKind.KITCHEN_TASK,
        )
        coEvery { api.updateKitchenTaskStatus(any(), any()) } returns conflict("ORDER_STATE_ERROR")
        engine.flush()
        val op = db.outboxDao().getById("op-ose")!!
        assertEquals(OutboxStatus.CONFLICT, op.status)
        assertNull(op.nextRetryAtEpochMs)
    }

    @Test
    fun futureNextRetry_skipsHttp() = runBlocking {
        insertOutbox(
            type = OutboxOperationType.ORDER_CREATE,
            payload = createPayload("op-later"),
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
        val payload = createPayload("op-stale")
        insertLocalOrder(createOpId = "op-stale")
        db.outboxDao().insert(
            OutboxOperationEntity(
                operationId = "op-stale",
                deviceId = "dev",
                operationType = OutboxOperationType.ORDER_CREATE,
                entityId = "ord-1",
                payload = payload,
                payloadHash = OutboxPayloadHasher.sha256Hex(payload),
                createdAtEpochMs = 1L,
                status = OutboxStatus.IN_PROGRESS,
                claimedAtEpochMs = clock.nowEpochMs() - 120_000L,
                claimedBy = "dead",
                leaseUntilEpochMs = clock.nowEpochMs() - 1_000L,
            ),
        )
        coEvery { api.createOrder(any()) } returns Response.success(orderDto())
        val result = engine.flush()
        assertEquals(1, result.recoveredStale)
        val op = db.outboxDao().getById("op-stale")!!
        assertEquals(OutboxStatus.CONFIRMED, op.status)
        assertEquals(payload, op.payload)
        assertEquals(OutboxPayloadHasher.sha256Hex(payload), op.payloadHash)
        assertEquals("op-stale", op.operationId)
        assertNull(op.claimedBy)
    }

    @Test
    fun leaseEqualNow_recoversAndSendsInSameFlush_preservingIdentity() = runBlocking {
        val payload = createPayload("op-eq")
        insertLocalOrder(createOpId = "op-eq")
        val now = clock.nowEpochMs()
        db.outboxDao().insert(
            OutboxOperationEntity(
                operationId = "op-eq",
                deviceId = "dev",
                operationType = OutboxOperationType.ORDER_CREATE,
                entityId = "ord-1",
                payload = payload,
                payloadHash = OutboxPayloadHasher.sha256Hex(payload),
                createdAtEpochMs = 1L,
                status = OutboxStatus.IN_PROGRESS,
                claimedAtEpochMs = now - 1_000L,
                claimedBy = "dead-worker",
                leaseUntilEpochMs = now,
            ),
        )
        coEvery { api.createOrder(any()) } returns Response.success(orderDto())

        val result = engine.flush()
        assertEquals(1, result.recoveredStale)
        assertEquals(1, result.confirmed)
        val op = db.outboxDao().getById("op-eq")!!
        assertEquals(OutboxStatus.CONFIRMED, op.status)
        assertEquals("op-eq", op.operationId)
        assertEquals(payload, op.payload)
        assertEquals(OutboxPayloadHasher.sha256Hex(payload), op.payloadHash)
        coVerify(exactly = 1) { api.createOrder(any()) }
    }

    @Test
    fun activeLease_survivesFirstFlush_thenRecoversOnSecondAfterExpiry() = runBlocking {
        val payload = createPayload("op-lease")
        insertLocalOrder(createOpId = "op-lease")
        val leaseUntil = clock.nowEpochMs() + 30_000L
        db.outboxDao().insert(
            OutboxOperationEntity(
                operationId = "op-lease",
                deviceId = "dev",
                operationType = OutboxOperationType.ORDER_CREATE,
                entityId = "ord-1",
                payload = payload,
                payloadHash = OutboxPayloadHasher.sha256Hex(payload),
                createdAtEpochMs = 1L,
                status = OutboxStatus.IN_PROGRESS,
                claimedAtEpochMs = clock.nowEpochMs(),
                claimedBy = "dead-worker",
                leaseUntilEpochMs = leaseUntil,
            ),
        )
        coEvery { api.createOrder(any()) } returns Response.success(orderDto())

        val first = engine.flush()
        assertEquals(0, first.recoveredStale)
        assertEquals(0, first.attempted)
        val mid = db.outboxDao().getById("op-lease")!!
        assertEquals(OutboxStatus.IN_PROGRESS, mid.status)
        assertEquals(payload, mid.payload)
        assertEquals("op-lease", mid.operationId)

        clock.advance(31_000L)
        val second = engine.flush()
        assertEquals(1, second.recoveredStale)
        val done = db.outboxDao().getById("op-lease")!!
        assertEquals(OutboxStatus.CONFIRMED, done.status)
        assertEquals(payload, done.payload)
        assertEquals(OutboxPayloadHasher.sha256Hex(payload), done.payloadHash)
        assertEquals("op-lease", done.operationId)
    }

    @Test
    fun concurrentFlush_noParallelHttp() = runTest {
        insertLocalOrder(createOpId = "op-c1")
        insertOutbox(OutboxOperationType.ORDER_CREATE, createPayload("op-c1"), id = "op-c1")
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
        insertLocalOrder(createOpId = "op-1")
        insertKitchenCache(taskId = "item-1")
        insertOutbox(OutboxOperationType.ORDER_CREATE, createPayload("op-1"), id = "op-1", entityId = "ord-1")
        insertOutbox(
            OutboxOperationType.KITCHEN_ITEM_STATUS,
            kitchenPayload("op-2"),
            id = "op-2",
            entityId = "item-1",
            targetKind = OutboxTargetKind.KITCHEN_TASK,
        )
        val order = mutableListOf<String>()
        coEvery { api.createOrder(any()) } answers {
            order += "create"
            Response.success(orderDto())
        }
        coEvery { api.updateKitchenTaskStatus(any(), any()) } answers {
            order += "kitchen"
            Response.success(kitchenTaskDto(taskId = "item-1", status = "PREPARING"))
        }
        engine.flush()
        assertEquals(listOf("create", "kitchen"), order)
    }

    @Test
    fun realCoroutineCancellation_duringHttp_persistsUnknown() = runBlocking {
        val payload = createPayload("op-cancel")
        insertOutbox(OutboxOperationType.ORDER_CREATE, payload, id = "op-cancel")
        val gate = CompletableDeferred<Unit>()
        coEvery { api.createOrder(any()) } coAnswers {
            gate.await()
            Response.success(orderDto())
        }

        val job = launch(Dispatchers.IO) {
            engine.flush()
        }
        delay(100)
        assertTrue(job.isActive)
        job.cancelAndJoin()

        val op = db.outboxDao().getById("op-cancel")!!
        assertEquals(OutboxStatus.UNKNOWN_RESULT, op.status)
        assertNull(op.claimedBy)
        assertNull(op.leaseUntilEpochMs)
        assertEquals("op-cancel", op.operationId)
        assertEquals(payload, op.payload)
        assertEquals(OutboxPayloadHasher.sha256Hex(payload), op.payloadHash)
        assertTrue(job.isCancelled)
    }

    @Test
    fun cancellation_duringPersist_afterHttp_leavesUnknownNotInProgress() = runBlocking {
        val payload = createPayload("op-persist-cancel")
        insertLocalOrder(createOpId = "op-persist-cancel")
        insertOutbox(OutboxOperationType.ORDER_CREATE, payload, id = "op-persist-cancel")

        val afterHttp = CompletableDeferred<Unit>()
        val allowPersist = CompletableDeferred<Unit>()
        coEvery { api.createOrder(any()) } coAnswers {
            afterHttp.complete(Unit)
            allowPersist.await()
            Response.success(orderDto())
        }

        val job = launch(Dispatchers.IO) {
            engine.flush()
        }
        afterHttp.await()
        // Cancel while HTTP suspended before returning — then complete HTTP under cancel.
        job.cancel()
        allowPersist.complete(Unit)
        job.join()

        val op = db.outboxDao().getById("op-persist-cancel")!!
        assertEquals(OutboxStatus.UNKNOWN_RESULT, op.status)
        assertNull(op.claimedBy)
        assertEquals(payload, op.payload)
        assertEquals("op-persist-cancel", op.operationId)
    }

    @Test
    fun mockThrownCancellation_stillPersistsUnknown() = runBlocking {
        val payload = createPayload("op-cancel-throw")
        insertOutbox(OutboxOperationType.ORDER_CREATE, payload, id = "op-cancel-throw")
        coEvery { api.createOrder(any()) } throws CancellationException("boom")
        try {
            engine.flush()
            fail("expected cancellation")
        } catch (_: CancellationException) {
        }
        val op = db.outboxDao().getById("op-cancel-throw")!!
        assertEquals(OutboxStatus.UNKNOWN_RESULT, op.status)
        assertEquals(payload, op.payload)
    }

    @Test
    fun failedCreate_doesNotSendDependentPayment() = runBlocking {
        insertLocalOrder(createOpId = "op-create")
        insertOutbox(OutboxOperationType.ORDER_CREATE, createPayload("op-create"), id = "op-create")
        insertOutbox(
            OutboxOperationType.ORDER_CONFIRM_PAYMENT,
            paymentPayload("op-pay"),
            id = "op-pay",
            dependsOn = "op-create",
        )
        coEvery { api.createOrder(any()) } returns conflict("PRICE_CONFLICT")
        engine.flush()
        coVerify(exactly = 0) { api.confirmPayment(any(), any()) }
        assertEquals(OutboxStatus.PENDING, db.outboxDao().getById("op-pay")!!.status)
    }

    @Test
    fun missingLocalOrder_onCreateSuccess_rollsBackToUnknown() = runBlocking {
        val payload = createPayload("op-nolocal")
        insertOutbox(OutboxOperationType.ORDER_CREATE, payload, id = "op-nolocal")
        coEvery { api.createOrder(any()) } returns Response.success(orderDto())

        val result = engine.flush()
        assertEquals(0, result.confirmed)
        assertEquals(1, result.retryScheduled)
        val op = db.outboxDao().getById("op-nolocal")!!
        assertEquals(OutboxStatus.UNKNOWN_RESULT, op.status)
        assertTrue(op.lastError!!.contains("LOCAL_MIRROR_MISSING"))
        assertEquals(payload, op.payload)
        assertNull(db.localOrderDao().getOrder("ord-1"))
    }

    @Test
    fun paymentSuccess_updatesOutboxAndPaymentMirrorAtomically() = runBlocking {
        insertLocalOrder(createOpId = "op-create", sync = LocalOrderSyncStatus.SYNCED, number = 42)
        // Create already confirmed dependency
        db.outboxDao().insert(
            OutboxOperationEntity(
                operationId = "op-create",
                deviceId = "dev-1",
                operationType = OutboxOperationType.ORDER_CREATE,
                entityId = "ord-1",
                payload = createPayload("op-create"),
                payloadHash = OutboxPayloadHasher.sha256Hex(createPayload("op-create")),
                createdAtEpochMs = 1L,
                status = OutboxStatus.CONFIRMED,
            ),
        )
        insertOutbox(
            OutboxOperationType.ORDER_CONFIRM_PAYMENT,
            paymentPayload("op-pay"),
            id = "op-pay",
            dependsOn = "op-create",
        )
        coEvery { api.confirmPayment(any(), any()) } returns Response.success(orderDto(payment = "PAID"))

        engine.flush()
        assertEquals(OutboxStatus.CONFIRMED, db.outboxDao().getById("op-pay")!!.status)
        assertEquals("PAID", db.localOrderDao().getOrder("ord-1")!!.paymentStatus)
        assertEquals(42L, db.localOrderDao().getOrder("ord-1")!!.serverNumber)
    }

    @Test
    fun operationIdMismatch_create_failsWithoutHttp() = runBlocking {
        insertLocalOrder(createOpId = "op-mismatch")
        insertOutbox(
            OutboxOperationType.ORDER_CREATE,
            createPayload("wrong-id"),
            id = "op-mismatch",
        )
        engine.flush()
        coVerify(exactly = 0) { api.createOrder(any()) }
        val op = db.outboxDao().getById("op-mismatch")!!
        assertEquals(OutboxStatus.FAILED_FINAL, op.status)
        assertTrue(op.lastError!!.contains("PAYLOAD_OPERATION_ID_MISMATCH"))
        assertEquals(createPayload("wrong-id"), op.payload)
        assertEquals(LocalOrderSyncStatus.FAILED_FINAL, db.localOrderDao().getOrder("ord-1")!!.syncStatus)
    }

    @Test
    fun operationIdMismatch_payment_failsWithoutHttp() = runBlocking {
        insertLocalOrder(createOpId = "x", sync = LocalOrderSyncStatus.SYNCED)
        db.outboxDao().insert(
            OutboxOperationEntity(
                operationId = "dep",
                deviceId = "dev-1",
                operationType = OutboxOperationType.ORDER_CREATE,
                entityId = "ord-1",
                payload = "{}",
                payloadHash = "h",
                createdAtEpochMs = 1L,
                status = OutboxStatus.CONFIRMED,
            ),
        )
        insertOutbox(
            OutboxOperationType.ORDER_CONFIRM_PAYMENT,
            paymentPayload("wrong-pay"),
            id = "op-pay-mm",
            dependsOn = "dep",
        )
        engine.flush()
        coVerify(exactly = 0) { api.confirmPayment(any(), any()) }
        assertEquals(OutboxStatus.FAILED_FINAL, db.outboxDao().getById("op-pay-mm")!!.status)
    }

    @Test
    fun operationIdMismatch_kitchen_failsWithoutHttp() = runBlocking {
        insertKitchenCache(taskId = "item-1")
        insertOutbox(
            OutboxOperationType.KITCHEN_ITEM_STATUS,
            kitchenPayload("wrong-kit"),
            id = "op-kit-mm",
            entityId = "item-1",
            targetKind = OutboxTargetKind.KITCHEN_TASK,
        )
        engine.flush()
        coVerify(exactly = 0) { api.updateKitchenTaskStatus(any(), any()) }
        val op = db.outboxDao().getById("op-kit-mm")!!
        assertEquals(OutboxStatus.FAILED_FINAL, op.status)
        assertTrue(op.lastError!!.contains("PAYLOAD_OPERATION_ID_MISMATCH"))
    }

    @Test
    fun corruptedPayload_failsFinalWithoutHttp() = runBlocking {
        insertLocalOrder(createOpId = "op-bad")
        insertOutbox(OutboxOperationType.ORDER_CREATE, "{not-json", id = "op-bad")
        engine.flush()
        coVerify(exactly = 0) { api.createOrder(any()) }
        assertEquals(OutboxStatus.FAILED_FINAL, db.outboxDao().getById("op-bad")!!.status)
        assertTrue(db.outboxDao().getById("op-bad")!!.lastError!!.contains("PAYLOAD_DECODE"))
    }

    @Test
    fun kitchenTask_legacyItemUsesItemEndpoint() = runBlocking {
        insertKitchenCache(taskId = "task-legacy", orderItemId = "oi-legacy", station = "HOT")
        insertOutbox(
            type = OutboxOperationType.KITCHEN_ITEM_STATUS,
            payload = kitchenPayload("op-legacy"),
            id = "op-legacy",
            entityId = "oi-legacy",
            targetKind = OutboxTargetKind.LEGACY_ITEM,
        )
        val bodySlot = slot<KitchenStatusUpdateRequestDto>()
        coEvery { api.updateKitchenItemStatus("oi-legacy", capture(bodySlot)) } returns Response.success(
            kitchenTaskDto(
                taskId = "task-legacy",
                orderItemId = "oi-legacy",
                status = "PREPARING",
                station = "HOT",
            ),
        )

        engine.flush()

        coVerify(exactly = 1) { api.updateKitchenItemStatus("oi-legacy", any()) }
        coVerify(exactly = 0) { api.updateKitchenTaskStatus(any(), any()) }
        assertEquals(OutboxStatus.CONFIRMED, db.outboxDao().getById("op-legacy")!!.status)
        assertEquals(OutboxTargetKind.LEGACY_ITEM, db.outboxDao().getById("op-legacy")!!.targetKind)
    }

    @Test
    fun kitchenTask_wrongTaskIdInResponse_notConfirmed() = runBlocking {
        insertKitchenCache(taskId = "item-9")
        insertOutbox(
            type = OutboxOperationType.KITCHEN_ITEM_STATUS,
            payload = kitchenPayload("op-mismatch"),
            id = "op-mismatch",
            entityId = "item-9",
            targetKind = OutboxTargetKind.KITCHEN_TASK,
        )
        coEvery { api.updateKitchenTaskStatus(any(), any()) } returns Response.success(
            kitchenTaskDto(taskId = "other-task", status = "PREPARING"),
        )

        engine.flush()

        val op = db.outboxDao().getById("op-mismatch")!!
        assertEquals(OutboxStatus.CONFLICT, op.status)
        assertTrue(op.lastError!!.contains("KITCHEN_TASK_ID_MISMATCH"))
    }

    @Test
    fun kitchenTask_hotAndColdIndependent() = runBlocking {
        insertKitchenCache(taskId = "task-hot", orderItemId = "oi-multi", station = "HOT")
        insertKitchenCache(taskId = "task-cold", orderItemId = "oi-multi", station = "COLD")
        insertOutbox(
            type = OutboxOperationType.KITCHEN_ITEM_STATUS,
            payload = kitchenPayload("op-hot"),
            id = "op-hot",
            entityId = "task-hot",
            targetKind = OutboxTargetKind.KITCHEN_TASK,
        )
        insertOutbox(
            type = OutboxOperationType.KITCHEN_ITEM_STATUS,
            payload = kitchenPayload("op-cold"),
            id = "op-cold",
            entityId = "task-cold",
            targetKind = OutboxTargetKind.KITCHEN_TASK,
        )
        val called = mutableListOf<String>()
        coEvery { api.updateKitchenTaskStatus(any(), any()) } answers {
            val taskId = firstArg<String>()
            called += taskId
            Response.success(
                kitchenTaskDto(
                    taskId = taskId,
                    orderItemId = "oi-multi",
                    status = "PREPARING",
                    station = if (taskId == "task-hot") "HOT" else "COLD",
                ),
            )
        }

        engine.flush()

        assertEquals(setOf("task-hot", "task-cold"), called.toSet())
        assertEquals(OutboxStatus.CONFIRMED, db.outboxDao().getById("op-hot")!!.status)
        assertEquals(OutboxStatus.CONFIRMED, db.outboxDao().getById("op-cold")!!.status)
    }

    @Test
    fun legacyConfirm_keepsLocalDesiredWhenTaskReadyPending() = runBlocking {
        seedKitchenDevice("HOT")
        insertKitchenCache(
            taskId = "task-hot",
            orderItemId = "oi-1",
            station = "HOT",
            status = "NEW",
        )
        db.kitchenItemDao().updateLocalDesired("task-hot", "READY", 1L)
        insertOutbox(
            type = OutboxOperationType.KITCHEN_ITEM_STATUS,
            payload = kitchenPayload("op-legacy"),
            id = "op-legacy",
            entityId = "oi-1",
            targetKind = OutboxTargetKind.LEGACY_ITEM,
        )
        val readyPayload = kitchenPayload("op-ready", status = "READY")
        insertOutbox(
            type = OutboxOperationType.KITCHEN_ITEM_STATUS,
            payload = readyPayload,
            id = "op-ready",
            entityId = "task-hot",
            dependsOn = "op-legacy",
            targetKind = OutboxTargetKind.KITCHEN_TASK,
        )
        // Fix createdAt so ready is newer tip.
        db.openHelper.writableDatabase.execSQL(
            "UPDATE outbox_operation SET createdAtEpochMs = 2 WHERE operationId = ?",
            arrayOf("op-ready"),
        )
        coEvery { api.updateKitchenItemStatus("oi-1", any()) } returns Response.success(
            kitchenTaskDto(taskId = "task-hot", orderItemId = "oi-1", status = "PREPARING", station = "HOT"),
        )
        // READY may become eligible in the same flush; force network failure so it stays unfinished.
        coEvery { api.updateKitchenTaskStatus("task-hot", any()) } throws SocketTimeoutException("t")

        engine.flush()

        assertEquals(OutboxStatus.CONFIRMED, db.outboxDao().getById("op-legacy")!!.status)
        assertEquals("PREPARING", db.kitchenItemDao().getById("task-hot")!!.serverStatus)
        assertEquals("READY", db.kitchenItemDao().getById("task-hot")!!.localDesiredStatus)
        assertTrue(
            db.outboxDao().getById("op-ready")!!.status == OutboxStatus.PENDING ||
                db.outboxDao().getById("op-ready")!!.status == OutboxStatus.UNKNOWN_RESULT,
        )
    }

    @Test
    fun legacyConfirm_doesNotTouchOtherStationDesired() = runBlocking {
        seedKitchenDevice("HOT")
        insertKitchenCache(taskId = "task-hot", orderItemId = "oi-multi", station = "HOT", status = "NEW")
        insertKitchenCache(taskId = "task-cold", orderItemId = "oi-multi", station = "COLD", status = "NEW")
        db.kitchenItemDao().updateLocalDesired("task-cold", "PREPARING", 1L)
        insertOutbox(
            type = OutboxOperationType.KITCHEN_ITEM_STATUS,
            payload = kitchenPayload("op-legacy"),
            id = "op-legacy",
            entityId = "oi-multi",
            targetKind = OutboxTargetKind.LEGACY_ITEM,
        )
        coEvery { api.updateKitchenItemStatus("oi-multi", any()) } returns Response.success(
            kitchenTaskDto(taskId = "task-hot", orderItemId = "oi-multi", status = "PREPARING", station = "HOT"),
        )

        engine.flush()

        assertEquals(OutboxStatus.CONFIRMED, db.outboxDao().getById("op-legacy")!!.status)
        assertEquals("PREPARING", db.kitchenItemDao().getById("task-hot")!!.serverStatus)
        assertEquals("NEW", db.kitchenItemDao().getById("task-cold")!!.serverStatus)
        assertEquals("PREPARING", db.kitchenItemDao().getById("task-cold")!!.localDesiredStatus)
    }

    @Test
    fun legacyResponse_unknownExplicitTaskId_notConfirmed() = runBlocking {
        seedKitchenDevice("HOT")
        insertKitchenCache(taskId = "task-hot", orderItemId = "oi-1", station = "HOT")
        insertOutbox(
            type = OutboxOperationType.KITCHEN_ITEM_STATUS,
            payload = kitchenPayload("op-legacy"),
            id = "op-legacy",
            entityId = "oi-1",
            targetKind = OutboxTargetKind.LEGACY_ITEM,
        )
        coEvery { api.updateKitchenItemStatus(any(), any()) } returns Response.success(
            kitchenTaskDto(
                taskId = "task-UNKNOWN",
                orderItemId = "oi-1",
                status = "PREPARING",
                station = "HOT",
            ),
        )

        engine.flush()

        val op = db.outboxDao().getById("op-legacy")!!
        assertEquals(OutboxStatus.CONFLICT, op.status)
        assertTrue(op.lastError!!.contains("KITCHEN_LEGACY_TASK_UNKNOWN"))
    }

    @Test
    fun legacyResponse_withoutExplicitTaskId_mapsByOrderItemAndStation() = runBlocking {
        seedKitchenDevice("HOT")
        insertKitchenCache(taskId = "task-hot", orderItemId = "oi-1", station = "HOT")
        insertOutbox(
            type = OutboxOperationType.KITCHEN_ITEM_STATUS,
            payload = kitchenPayload("op-legacy"),
            id = "op-legacy",
            entityId = "oi-1",
            targetKind = OutboxTargetKind.LEGACY_ITEM,
        )
        coEvery { api.updateKitchenItemStatus(any(), any()) } returns Response.success(
            kitchenTaskDto(
                taskId = "task-hot",
                orderItemId = "oi-1",
                status = "PREPARING",
                station = "HOT",
                includeExplicitTaskId = false,
            ),
        )

        engine.flush()

        assertEquals(OutboxStatus.CONFIRMED, db.outboxDao().getById("op-legacy")!!.status)
        assertEquals("PREPARING", db.kitchenItemDao().getById("task-hot")!!.serverStatus)
    }

    @Test
    fun legacyResponse_stationMismatch_notConfirmed() = runBlocking {
        seedKitchenDevice("HOT")
        insertKitchenCache(taskId = "task-hot", orderItemId = "oi-1", station = "HOT")
        insertOutbox(
            type = OutboxOperationType.KITCHEN_ITEM_STATUS,
            payload = kitchenPayload("op-legacy"),
            id = "op-legacy",
            entityId = "oi-1",
            targetKind = OutboxTargetKind.LEGACY_ITEM,
        )
        coEvery { api.updateKitchenItemStatus(any(), any()) } returns Response.success(
            kitchenTaskDto(
                taskId = "task-hot",
                orderItemId = "oi-1",
                status = "PREPARING",
                station = "COLD",
            ),
        )

        engine.flush()

        val op = db.outboxDao().getById("op-legacy")!!
        assertEquals(OutboxStatus.CONFLICT, op.status)
        assertTrue(op.lastError!!.contains("KITCHEN_LEGACY_STATION_MISMATCH"))
    }

    @Test
    fun legacyResponse_stationMismatch_withMultipleLocalTasks_conflict() = runBlocking {
        seedKitchenDevice("HOT")
        insertKitchenCache(taskId = "task-hot", orderItemId = "oi-multi", station = "HOT")
        insertKitchenCache(taskId = "task-cold", orderItemId = "oi-multi", station = "COLD")
        insertOutbox(
            type = OutboxOperationType.KITCHEN_ITEM_STATUS,
            payload = kitchenPayload("op-legacy"),
            id = "op-legacy",
            entityId = "oi-multi",
            targetKind = OutboxTargetKind.LEGACY_ITEM,
        )
        coEvery { api.updateKitchenItemStatus(any(), any()) } returns Response.success(
            kitchenTaskDto(
                taskId = "ignored-id",
                orderItemId = "oi-multi",
                status = "PREPARING",
                station = "GRILL",
                includeExplicitTaskId = false,
            ),
        )

        engine.flush()

        val op = db.outboxDao().getById("op-legacy")!!
        assertEquals(OutboxStatus.CONFLICT, op.status)
        assertTrue(op.lastError!!.contains("KITCHEN_LEGACY_STATION_MISMATCH"))
        assertEquals("NEW", db.kitchenItemDao().getById("task-hot")!!.serverStatus)
        assertEquals("NEW", db.kitchenItemDao().getById("task-cold")!!.serverStatus)
        assertEquals("PREPARING", db.kitchenItemDao().getById("task-hot")!!.localDesiredStatus)
        assertEquals("PREPARING", db.kitchenItemDao().getById("task-cold")!!.localDesiredStatus)
    }

    @Test
    fun legacyResponse_orderItemMismatch_notConfirmed() = runBlocking {
        seedKitchenDevice("HOT")
        insertKitchenCache(taskId = "task-hot", orderItemId = "oi-1", station = "HOT")
        insertOutbox(
            type = OutboxOperationType.KITCHEN_ITEM_STATUS,
            payload = kitchenPayload("op-legacy"),
            id = "op-legacy",
            entityId = "oi-1",
            targetKind = OutboxTargetKind.LEGACY_ITEM,
        )
        coEvery { api.updateKitchenItemStatus(any(), any()) } returns Response.success(
            kitchenTaskDto(taskId = "task-hot", orderItemId = "oi-OTHER", status = "PREPARING", station = "HOT"),
        )

        engine.flush()

        val op = db.outboxDao().getById("op-legacy")!!
        assertEquals(OutboxStatus.CONFLICT, op.status)
        assertTrue(op.lastError!!.contains("KITCHEN_ORDER_ITEM_ID_MISMATCH"))
    }

    @Test
    fun legacyResponse_taskIdPointsToOtherLocalRow_notConfirmed() = runBlocking {
        seedKitchenDevice("HOT")
        insertKitchenCache(taskId = "task-a", orderItemId = "oi-a", station = "HOT")
        insertKitchenCache(taskId = "task-b", orderItemId = "oi-b", station = "HOT")
        insertOutbox(
            type = OutboxOperationType.KITCHEN_ITEM_STATUS,
            payload = kitchenPayload("op-legacy"),
            id = "op-legacy",
            entityId = "oi-a",
            targetKind = OutboxTargetKind.LEGACY_ITEM,
        )
        // Response claims task-b while legacy entity is oi-a → local orderItem mismatch.
        coEvery { api.updateKitchenItemStatus(any(), any()) } returns Response.success(
            kitchenTaskDto(taskId = "task-b", orderItemId = "oi-a", status = "PREPARING", station = "HOT"),
        )

        engine.flush()

        val op = db.outboxDao().getById("op-legacy")!!
        assertEquals(OutboxStatus.CONFLICT, op.status)
        assertTrue(op.lastError!!.contains("KITCHEN_LEGACY_TASK_ORDER_ITEM_MISMATCH"))
    }

    @Test
    fun tryClaim_secondCallerLoses() = runBlocking {
        insertOutbox(OutboxOperationType.ORDER_CREATE, createPayload("op-race"), id = "op-race")
        val dao = db.outboxDao()
        val now = clock.nowEpochMs()
        val a = dao.tryClaim("op-race", now, "w1", now + 60_000)
        val b = dao.tryClaim("op-race", now, "w2", now + 60_000)
        assertNotNull(a)
        assertNull(b)
        assertEquals("w1", a!!.claimedBy)
    }

    // --- helpers ---

    private fun createPayload(operationId: String): String {
        val dto = CreateOrderRequestDto(
            operationId = operationId,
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

    private fun paymentPayload(operationId: String): String =
        paymentAdapter.toJson(
            ConfirmPaymentRequestDto(
                operationId = operationId,
                paymentMethod = "CASH_EXTERNAL",
                paymentReference = "r1",
                paidAt = "2026-11-30T12:05:00Z",
            ),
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

    private suspend fun insertLocalOrder(
        createOpId: String,
        sync: LocalOrderSyncStatus = LocalOrderSyncStatus.PENDING_SYNC,
        number: Long? = null,
    ) {
        db.localOrderDao().insertOrder(
            LocalOrderEntity(
                orderUuid = "ord-1",
                serverNumber = number,
                syncStatus = sync,
                paymentStatus = "UNPAID",
                previewTotalKopecks = 35000,
                serverTotalKopecks = number?.let { 70000L },
                menuVersion = 3,
                clientCreatedAt = "2026-11-30T12:00:00Z",
                createOperationId = createOpId,
                createPayloadHash = "hash-create",
                createdAtEpochMs = 1L,
                updatedAtEpochMs = 1L,
            ),
        )
    }

    private suspend fun seedKitchenDevice(station: String) {
        db.registeredDeviceDao().upsert(
            ru.vkysno.app.core.database.RegisteredDeviceEntity(
                id = "dev-1",
                name = "Kitchen",
                deviceType = "KITCHEN",
                role = "KITCHEN",
                kitchenStationCode = station,
                isActive = true,
                registeredAt = null,
                appVersion = "1",
            ),
        )
    }

    private fun kitchenPayload(operationId: String, status: String = "PREPARING"): String =
        kitchenAdapter.toJson(
            KitchenStatusUpdateRequestDto(status = status, operationId = operationId),
        )

    private suspend fun insertKitchenCache(
        taskId: String,
        orderItemId: String = "oi-$taskId",
        station: String = "HOT",
        status: String = "NEW",
    ) {
        db.kitchenItemDao().upsert(
            KitchenItemEntity(
                taskId = taskId,
                orderItemId = orderItemId,
                orderId = "ord-1",
                orderNumber = 1,
                productName = "Soup",
                quantity = 1,
                comment = "",
                stationCode = station,
                serverStatus = status,
                localDesiredStatus = "PREPARING",
                createdAt = "t",
                updatedAtEpochMs = 1L,
                cachedAtEpochMs = 1L,
            ),
        )
    }

    private fun kitchenTaskDto(
        taskId: String,
        orderItemId: String = "oi-$taskId",
        status: String,
        station: String = "HOT",
        /** When false, omit explicit task_id (legacy may only send id). */
        includeExplicitTaskId: Boolean = true,
    ) = KitchenItemDto(
        id = taskId,
        taskId = if (includeExplicitTaskId) taskId else null,
        orderItemId = orderItemId,
        orderId = "ord-1",
        orderNumber = 1,
        productName = "Soup",
        quantity = 1,
        status = status,
        kitchenStationCode = station,
        createdAt = "t",
    )

    private suspend fun insertOutbox(
        type: OutboxOperationType,
        payload: String,
        id: String,
        entityId: String = "ord-1",
        dependsOn: String? = null,
        status: OutboxStatus = OutboxStatus.PENDING,
        nextRetry: Long? = null,
        retryCount: Int = 0,
        targetKind: OutboxTargetKind = OutboxTargetKind.LEGACY_ITEM,
    ) {
        db.outboxDao().insert(
            OutboxOperationEntity(
                operationId = id,
                deviceId = "dev-1",
                operationType = type,
                entityId = entityId,
                payload = payload,
                payloadHash = OutboxPayloadHasher.sha256Hex(payload),
                createdAtEpochMs = when (id) {
                    "op-1", "op-create", "op-a" -> 1L
                    "op-2", "op-pay", "op-b" -> 2L
                    else -> 1L
                },
                retryCount = retryCount,
                nextRetryAtEpochMs = nextRetry,
                status = status,
                dependsOnOperationId = dependsOn,
                targetKind = targetKind,
            ),
        )
    }

    private class MutableSyncClock(private var now: Long) : SyncClock {
        override fun nowEpochMs(): Long = now
        fun advance(deltaMs: Long) {
            now += deltaMs
        }
    }
}
