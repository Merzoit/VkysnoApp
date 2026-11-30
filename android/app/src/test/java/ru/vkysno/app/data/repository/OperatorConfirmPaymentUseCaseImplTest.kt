package ru.vkysno.app.data.repository

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import retrofit2.Response
import ru.vkysno.app.core.database.LocalOrderEntity
import ru.vkysno.app.core.database.LocalOrderSyncStatus
import ru.vkysno.app.core.database.OutboxOperationEntity
import ru.vkysno.app.core.database.OutboxOperationType
import ru.vkysno.app.core.database.OutboxStatus
import ru.vkysno.app.core.database.RegisteredDeviceEntity
import ru.vkysno.app.core.database.VkysnoDatabase
import ru.vkysno.app.core.sync.ConfirmPaymentPayloadFactory
import ru.vkysno.app.core.sync.OutboxHttpSender
import ru.vkysno.app.core.sync.OutboxPayloadHasher
import ru.vkysno.app.core.sync.SyncClock
import ru.vkysno.app.core.sync.SyncEngine
import ru.vkysno.app.data.remote.NetworkErrorMapper
import ru.vkysno.app.data.remote.VkysnoApi
import ru.vkysno.app.data.remote.dto.ConfirmPaymentRequestDto
import ru.vkysno.app.data.remote.dto.OrderDto
import ru.vkysno.app.domain.model.ConfirmPaymentDraft
import ru.vkysno.app.domain.operator.OperatorConfirmResult

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class OperatorConfirmPaymentUseCaseImplTest {

    private lateinit var db: VkysnoDatabase
    private val api = mockk<VkysnoApi>()
    private val moshi = Moshi.Builder().addLast(KotlinJsonAdapterFactory()).build()
    private lateinit var useCase: OperatorConfirmPaymentUseCaseImpl
    private lateinit var syncEngine: SyncEngine
    private lateinit var payloadFactory: ConfirmPaymentPayloadFactory
    private var nowMs: Long = 1_000_000L

    @Before
    fun setUp() = runBlocking {
        nowMs = 1_000_000L
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, VkysnoDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        db.registeredDeviceDao().upsert(
            RegisteredDeviceEntity(
                id = "dev-1",
                name = "Op",
                deviceType = "OPERATOR",
                role = "OPERATOR",
                kitchenStationCode = null,
                isActive = true,
                registeredAt = null,
                appVersion = "1",
            ),
        )
        syncEngine = SyncEngine(
            database = db,
            outboxDao = db.outboxDao(),
            localOrderDao = db.localOrderDao(),
            kitchenItemDao = db.kitchenItemDao(),
            deviceDao = db.registeredDeviceDao(),
            syncStateDao = db.syncStateDao(),
            httpSender = OutboxHttpSender(api, moshi, NetworkErrorMapper(moshi)),
            kitchenPayloadFactory = ru.vkysno.app.core.sync.KitchenStatusPayloadFactory(moshi),
            taskOutboxLinker = ru.vkysno.app.core.sync.KitchenTaskOutboxLinker(
                db.outboxDao(),
                db.kitchenItemDao(),
            ),
            clock = SyncClock { nowMs },
        )
        payloadFactory = ConfirmPaymentPayloadFactory(moshi)
        useCase = OperatorConfirmPaymentUseCaseImpl(
            database = db,
            localOrderDao = db.localOrderDao(),
            outboxDao = db.outboxDao(),
            deviceDao = db.registeredDeviceDao(),
            payloadFactory = payloadFactory,
            syncEngine = syncEngine,
            syncCoordinator = io.mockk.mockk(relaxed = true),
        )
        seedSyncedOrder()
    }

    @After
    fun tearDown() {
        db.close()
    }

    private suspend fun seedSyncedOrder() {
        val now = 1L
        db.localOrderDao().insertOrder(
            LocalOrderEntity(
                orderUuid = "ord-1",
                serverNumber = 42,
                syncStatus = LocalOrderSyncStatus.SYNCED,
                paymentStatus = "UNPAID",
                previewTotalKopecks = 35000,
                serverTotalKopecks = 35000,
                menuVersion = 1,
                clientCreatedAt = "2026-11-30T12:00:00Z",
                createOperationId = "op-create",
                createPayloadHash = "h",
                createdAtEpochMs = now,
                updatedAtEpochMs = now,
            ),
        )
        db.outboxDao().insert(
            OutboxOperationEntity(
                operationId = "op-create",
                deviceId = "dev-1",
                operationType = OutboxOperationType.ORDER_CREATE,
                entityId = "ord-1",
                payload = "{}",
                payloadHash = "h",
                createdAtEpochMs = now,
                status = OutboxStatus.CONFIRMED,
            ),
        )
    }

    private fun draft(op: String = "op-pay") = ConfirmPaymentDraft(
        orderId = "ord-1",
        operationId = op,
        paymentMethod = "CASH_EXTERNAL",
        paymentReference = "r1",
        paidAt = "2026-11-30T12:05:00Z",
    )

    @Test
    fun paymentOutbox_createdAtomically_andDependsOnCreate() = runBlocking {
        coEvery { api.confirmPayment(any(), any()) } returns Response.success(orderDto(paid = true))
        val result = useCase.execute(draft(), "op-create")
        assertTrue(result is OperatorConfirmResult.Confirmed)

        val op = db.outboxDao().getById("op-pay")!!
        assertEquals(OutboxOperationType.ORDER_CONFIRM_PAYMENT, op.operationType)
        assertEquals("op-create", op.dependsOnOperationId)
        assertEquals(OutboxStatus.CONFIRMED, op.status)
        assertEquals("PAID", db.localOrderDao().getOrder("ord-1")!!.paymentStatus)
    }

    @Test
    fun cannotConfirmBeforeSynced() = runBlocking {
        db.localOrderDao().updateSyncStatus("ord-1", LocalOrderSyncStatus.PENDING_SYNC, 2L)
        val err = useCase.enqueueIfNeeded(draft(), "op-create")
        assertNotNull(err)
        assertNull(db.outboxDao().getById("op-pay"))
    }

    @Test
    fun doubleEnqueue_sameDraft_noDuplicate() = runBlocking {
        assertNull(useCase.enqueueIfNeeded(draft(), "op-create"))
        assertNull(useCase.enqueueIfNeeded(draft(), "op-create"))
        assertEquals(
            1,
            db.outboxDao().getByEntityId("ord-1")
                .count { it.operationType == OutboxOperationType.ORDER_CONFIRM_PAYMENT },
        )
    }

    @Test
    fun retryUsesSameOperationIdAndPayload() = runBlocking {
        coEvery { api.confirmPayment(any(), any()) } throws java.net.SocketTimeoutException("t")
        useCase.execute(draft(), "op-create")
        val first = db.outboxDao().getById("op-pay")!!
        assertEquals(OutboxStatus.UNKNOWN_RESULT, first.status)
        assertEquals("UNPAID", db.localOrderDao().getOrder("ord-1")!!.paymentStatus)

        // Advance past backoff so SyncEngine can reclaim UNKNOWN_RESULT.
        nowMs = (first.nextRetryAtEpochMs ?: nowMs) + 1
        coEvery { api.confirmPayment(any(), any()) } returns Response.success(orderDto(paid = true))
        useCase.execute(draft(), "op-create")
        val second = db.outboxDao().getById("op-pay")!!
        assertEquals(first.payload, second.payload)
        assertEquals(first.operationId, second.operationId)
        assertEquals(OutboxStatus.CONFIRMED, second.status)
    }

    @Test
    fun unknownResult_blocksNewPaymentOperation() = runBlocking {
        useCase.enqueueIfNeeded(draft("op-pay-a"), "op-create")
        db.openHelper.writableDatabase.execSQL(
            "UPDATE outbox_operation SET status = 'UNKNOWN_RESULT' WHERE operationId = ?",
            arrayOf("op-pay-a"),
        )
        val err = useCase.enqueueIfNeeded(draft("op-pay-b"), "op-create")
        assertNotNull(err)
        assertNull(db.outboxDao().getById("op-pay-b"))
    }

    @Test
    fun paymentMirrorUpdatesOnlyAfterServerConfirm() = runBlocking {
        coEvery { api.confirmPayment(any(), any()) } throws java.net.SocketTimeoutException("t")
        useCase.execute(draft(), "op-create")
        assertEquals("UNPAID", db.localOrderDao().getOrder("ord-1")!!.paymentStatus)
        val op = db.outboxDao().getById("op-pay")!!
        nowMs = (op.nextRetryAtEpochMs ?: nowMs) + 1

        coEvery { api.confirmPayment(any(), any()) } returns Response.success(orderDto(paid = true))
        useCase.execute(draft(), "op-create")
        assertEquals("PAID", db.localOrderDao().getOrder("ord-1")!!.paymentStatus)
    }

    @Test
    fun paymentConflict_blocksDuplicate() = runBlocking {
        useCase.enqueueIfNeeded(draft("op-pay-c"), "op-create")
        db.openHelper.writableDatabase.execSQL(
            "UPDATE outbox_operation SET status = 'CONFLICT' WHERE operationId = ?",
            arrayOf("op-pay-c"),
        )
        val err = useCase.enqueueIfNeeded(draft("op-pay-d"), "op-create")
        assertNotNull(err)
        assertTrue(err!!.toUserMessage().contains("незавершённ") || err.toString().contains("CONFLICT"))
        assertNull(db.outboxDao().getById("op-pay-d"))
    }

    @Test
    fun payload_operationIdMatchesOutbox() = runBlocking {
        useCase.enqueueIfNeeded(draft(), "op-create")
        val op = db.outboxDao().getById("op-pay")!!
        val dto = moshi.adapter(ConfirmPaymentRequestDto::class.java).fromJson(op.payload)!!
        assertEquals("op-pay", dto.operationId)
        assertEquals(OutboxPayloadHasher.sha256Hex(op.payload), op.payloadHash)
    }

    @Test
    fun mismatchedOperationIdOnReuse_detected() = runBlocking {
        useCase.enqueueIfNeeded(draft("op-pay"), "op-create")
        // Same orderId but different operationId while matching row exists under other id —
        // attempt with wrong id against existing entity blocking: first create UNKNOWN then new.
        // Direct integrity: call enqueue with same op id but different payload hash fields.
        val bad = draft("op-pay").copy(paymentMethod = "CARD_EXTERNAL")
        val err = useCase.enqueueIfNeeded(bad, "op-create")
        assertNotNull(err)
    }

    @Test
    fun entityIdMismatch_detected() = runBlocking {
        useCase.enqueueIfNeeded(draft(), "op-create")
        val op = db.outboxDao().getById("op-pay")!!
        db.openHelper.writableDatabase.execSQL(
            "UPDATE outbox_operation SET entityId = ? WHERE operationId = ?",
            arrayOf("other-ord", "op-pay"),
        )
        val err = useCase.enqueueIfNeeded(draft(), "op-create")
        assertNotNull(err)
        // Original payload still there under op-pay but entity corrupted.
        assertEquals(op.payload, db.outboxDao().getById("op-pay")!!.payload)
    }

    @Test
    fun paymentHashTamper_detectedBeforeHttp() = runBlocking {
        useCase.enqueueIfNeeded(draft(), "op-create")
        val original = db.outboxDao().getById("op-pay")!!.payload
        val tampered = original.replace("CASH_EXTERNAL", "CARD_EXTERNAL")
        db.openHelper.writableDatabase.execSQL(
            "UPDATE outbox_operation SET payload = ? WHERE operationId = ?",
            arrayOf(tampered, "op-pay"),
        )
        syncEngine.flush()
        coVerify(exactly = 0) { api.confirmPayment(any(), any()) }
        assertEquals(OutboxStatus.FAILED_FINAL, db.outboxDao().getById("op-pay")!!.status)
    }

    @Test
    fun conflictResponse_keepsUnpaid() = runBlocking {
        coEvery { api.confirmPayment(any(), any()) } returns Response.error(
            409,
            """{"error":{"code":"IDEMPOTENCY_CONFLICT","message":"x"}}"""
                .toResponseBody("application/json".toMediaType()),
        )
        val result = useCase.execute(draft(), "op-create")
        assertTrue(result is OperatorConfirmResult.Conflict)
        assertEquals("UNPAID", db.localOrderDao().getOrder("ord-1")!!.paymentStatus)
        assertEquals(OutboxStatus.CONFLICT, db.outboxDao().getById("op-pay")!!.status)
    }

    private fun orderDto(paid: Boolean = false) = OrderDto(
        id = "ord-1",
        number = 42,
        paymentStatus = if (paid) "PAID" else "UNPAID",
        cookingStatus = "NEW",
        subtotal = 35000,
        total = 35000,
        paymentMethod = if (paid) "CASH_EXTERNAL" else null,
    )
}
