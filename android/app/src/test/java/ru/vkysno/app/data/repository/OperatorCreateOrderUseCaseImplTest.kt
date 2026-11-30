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
import ru.vkysno.app.core.database.LocalOrderSyncStatus
import ru.vkysno.app.core.database.OutboxOperationEntity
import ru.vkysno.app.core.database.OutboxOperationType
import ru.vkysno.app.core.database.OutboxStatus
import ru.vkysno.app.core.database.RegisteredDeviceEntity
import ru.vkysno.app.core.database.VkysnoDatabase
import ru.vkysno.app.core.sync.CreateOrderPayloadFactory
import ru.vkysno.app.core.sync.OutboxHttpSender
import ru.vkysno.app.core.sync.OutboxPayloadHasher
import ru.vkysno.app.core.sync.SyncClock
import ru.vkysno.app.core.sync.SyncEngine
import ru.vkysno.app.data.remote.NetworkErrorMapper
import ru.vkysno.app.data.remote.VkysnoApi
import ru.vkysno.app.data.remote.dto.CreateOrderRequestDto
import ru.vkysno.app.data.remote.dto.OrderDto
import ru.vkysno.app.domain.model.CreateOrderDraft
import ru.vkysno.app.domain.model.CreateOrderItemDraft
import ru.vkysno.app.domain.operator.OperatorCreateResult

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class OperatorCreateOrderUseCaseImplTest {

    private lateinit var db: VkysnoDatabase
    private val api = mockk<VkysnoApi>()
    private val moshi = Moshi.Builder().addLast(KotlinJsonAdapterFactory()).build()
    private lateinit var useCase: OperatorCreateOrderUseCaseImpl
    private lateinit var syncEngine: SyncEngine

    @Before
    fun setUp() = runBlocking {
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
            clock = SyncClock { 1_000_000L },
        )
        useCase = OperatorCreateOrderUseCaseImpl(
            database = db,
            localOrderDao = db.localOrderDao(),
            outboxDao = db.outboxDao(),
            deviceDao = db.registeredDeviceDao(),
            payloadFactory = CreateOrderPayloadFactory(moshi),
            syncEngine = syncEngine,
            syncCoordinator = io.mockk.mockk(relaxed = true),
        )
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun localCreate_persistsOrderItemsAndOutbox() = runBlocking {
        coEvery { api.createOrder(any()) } returns Response.success(orderDto())
        val draft = draft()
        val result = useCase.execute(draft)
        assertTrue(result is OperatorCreateResult.Synced)

        val order = db.localOrderDao().getOrder(draft.orderId)!!
        assertEquals(LocalOrderSyncStatus.SYNCED, order.syncStatus)
        assertEquals("UNPAID", order.paymentStatus)
        assertEquals(1, db.localOrderDao().getItems(draft.orderId).size)
        assertEquals(35000L, db.localOrderDao().getItems(draft.orderId)[0].unitPriceKopecks)

        val op = db.outboxDao().getById(draft.operationId)!!
        assertEquals(OutboxStatus.CONFIRMED, op.status)
        assertEquals(OutboxOperationType.ORDER_CREATE, op.operationType)
    }

    @Test
    fun enqueue_isAtomic_rollbackWhenOutboxConflicts() = runBlocking {
        val draft = draft(op = "op-dup")
        // Pre-seed outbox with same operation id → insert outbox fails → whole tx rolls back.
        db.outboxDao().insert(
            OutboxOperationEntity(
                operationId = "op-dup",
                deviceId = "dev-1",
                operationType = OutboxOperationType.ORDER_CREATE,
                entityId = "other",
                payload = "{}",
                payloadHash = "x",
                createdAtEpochMs = 1L,
                status = OutboxStatus.PENDING,
            ),
        )
        val err = useCase.enqueueIfNeeded(draft)
        assertNotNull(err)
        assertNull(db.localOrderDao().getOrder(draft.orderId))
    }

    @Test
    fun payload_operationIdAndHashMatchOutbox() = runBlocking {
        coEvery { api.createOrder(any()) } returns Response.success(orderDto())
        val draft = draft()
        useCase.enqueueIfNeeded(draft)
        val op = db.outboxDao().getById(draft.operationId)!!
        val dto = moshi.adapter(CreateOrderRequestDto::class.java).fromJson(op.payload)!!
        assertEquals(draft.operationId, dto.operationId)
        assertEquals(draft.orderId, dto.id)
        assertEquals(OutboxPayloadHasher.sha256Hex(op.payload), op.payloadHash)
    }

    @Test
    fun snapshot_pricesSurviveMenuIrrelevantChanges() = runBlocking {
        coEvery { api.createOrder(any()) } returns Response.success(orderDto())
        val draft = draft(price = 12345)
        useCase.enqueueIfNeeded(draft)
        assertEquals(12345L, db.localOrderDao().getItems(draft.orderId).single().unitPriceKopecks)
        assertEquals(12345L, db.localOrderDao().getOrder(draft.orderId)!!.previewTotalKopecks)
    }

    @Test
    fun offlineCreate_staysUnpaidAndAwaitingWhenNetworkFails() = runBlocking {
        coEvery { api.createOrder(any()) } throws java.net.SocketTimeoutException("t")
        val draft = draft()
        val result = useCase.execute(draft)
        // Timeout → outbox UNKNOWN_RESULT (distinct from plain AwaitingSync).
        assertTrue(result is OperatorCreateResult.UnknownResult)
        assertEquals("UNPAID", db.localOrderDao().getOrder(draft.orderId)!!.paymentStatus)
        assertEquals(LocalOrderSyncStatus.PENDING_SYNC, db.localOrderDao().getOrder(draft.orderId)!!.syncStatus)
        assertEquals(OutboxStatus.UNKNOWN_RESULT, db.outboxDao().getById(draft.operationId)!!.status)
        assertNull(db.outboxDao().getByEntityId(draft.orderId).firstOrNull { it.operationType.name.contains("PAYMENT") })
    }

    @Test
    fun doubleEnqueue_doesNotDuplicate() = runBlocking {
        coEvery { api.createOrder(any()) } returns Response.success(orderDto())
        val draft = draft()
        assertNull(useCase.enqueueIfNeeded(draft))
        assertNull(useCase.enqueueIfNeeded(draft))
        assertEquals(1, db.localOrderDao().getAllOrders().size)
        assertEquals(1, db.outboxDao().getByEntityId(draft.orderId).size)
    }

    @Test
    fun doubleEnqueue_mismatchedOperationId_detected() = runBlocking {
        val draft = draft(op = "op-1")
        assertNull(useCase.enqueueIfNeeded(draft))
        val bad = draft(op = "op-2", orderId = "ord-1")
        val err = useCase.enqueueIfNeeded(bad)
        assertNotNull(err)
        assertEquals(1, db.outboxDao().getByEntityId("ord-1").size)
    }

    @Test
    fun doubleEnqueue_mismatchedEntityId_detected() = runBlocking {
        val draft = draft(op = "op-1", orderId = "ord-1")
        assertNull(useCase.enqueueIfNeeded(draft))
        // Same operationId pointing at different order id.
        val bad = draft(op = "op-1", orderId = "ord-other")
        val err = useCase.enqueueIfNeeded(bad)
        assertNotNull(err)
        assertNull(db.localOrderDao().getOrder("ord-other"))
    }

    @Test
    fun doubleEnqueue_payloadHashMismatch_detected() = runBlocking {
        val draft = draft(op = "op-1", price = 100)
        assertNull(useCase.enqueueIfNeeded(draft))
        val bad = draft(op = "op-1", price = 999)
        val err = useCase.enqueueIfNeeded(bad)
        assertNotNull(err)
    }

    @Test
    fun conflict_keepsLocalOrder() = runBlocking {
        coEvery { api.createOrder(any()) } returns Response.error(
            409,
            """{"error":{"code":"PRICE_CONFLICT","message":"x"}}"""
                .toResponseBody("application/json".toMediaType()),
        )
        val draft = draft()
        val result = useCase.execute(draft)
        assertTrue(result is OperatorCreateResult.Conflict)
        assertEquals(LocalOrderSyncStatus.CONFLICT, db.localOrderDao().getOrder(draft.orderId)!!.syncStatus)
        assertEquals(OutboxStatus.CONFLICT, db.outboxDao().getById(draft.operationId)!!.status)
    }

    @Test
    fun payloadTamper_detectedBeforeHttp() = runBlocking {
        val draft = draft(op = "op-tamper")
        useCase.enqueueIfNeeded(draft)
        val original = db.outboxDao().getById("op-tamper")!!.payload
        val tampered = original.replace("Burger", "HackedBurger")
        assertTrue(tampered != original)
        // Corrupt stored payload without updating hash (simulate storage corruption).
        db.openHelper.writableDatabase.execSQL(
            "UPDATE outbox_operation SET payload = ? WHERE operationId = ?",
            arrayOf(tampered, "op-tamper"),
        )
        syncEngine.flush()
        coVerify(exactly = 0) { api.createOrder(any()) }
        assertEquals(OutboxStatus.FAILED_FINAL, db.outboxDao().getById("op-tamper")!!.status)
        assertTrue(db.outboxDao().getById("op-tamper")!!.lastError!!.contains("PAYLOAD_HASH_MISMATCH"))
    }

    private fun draft(
        op: String = "op-1",
        orderId: String = "ord-1",
        price: Long = 35000,
    ) = CreateOrderDraft(
        orderId = orderId,
        operationId = op,
        clientCreatedAt = "2026-11-30T12:00:00Z",
        menuVersion = 3,
        comment = "",
        items = listOf(
            CreateOrderItemDraft(
                itemId = "item-1",
                productId = "prod-1",
                quantity = 1,
                comment = "",
                productName = "Burger",
                unitPriceKopecks = price,
                kitchenStationCode = "HOT",
                menuVersion = 3,
            ),
        ),
    )

    private fun orderDto() = OrderDto(
        id = "ord-1",
        number = 42,
        paymentStatus = "UNPAID",
        cookingStatus = "NEW",
        subtotal = 35000,
        total = 35000,
    )
}
