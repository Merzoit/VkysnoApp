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
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import retrofit2.Response
import ru.vkysno.app.core.database.KitchenItemEntity
import ru.vkysno.app.core.database.OutboxOperationType
import ru.vkysno.app.core.database.OutboxStatus
import ru.vkysno.app.core.database.OutboxTargetKind
import ru.vkysno.app.core.database.RegisteredDeviceEntity
import ru.vkysno.app.core.database.VkysnoDatabase
import ru.vkysno.app.core.sync.KitchenStatusPayloadFactory
import ru.vkysno.app.core.sync.OutboxHttpSender
import ru.vkysno.app.core.sync.SyncClock
import ru.vkysno.app.core.sync.SyncEngine
import ru.vkysno.app.data.remote.NetworkErrorMapper
import ru.vkysno.app.data.remote.VkysnoApi
import ru.vkysno.app.data.remote.dto.KitchenItemDto
import ru.vkysno.app.domain.kitchen.KitchenUpdateResult
import ru.vkysno.app.domain.model.KitchenItemStatus
import java.net.SocketTimeoutException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class KitchenUpdateItemStatusUseCaseImplTest {

    private lateinit var db: VkysnoDatabase
    private val api = mockk<VkysnoApi>()
    private val moshi = Moshi.Builder().addLast(KotlinJsonAdapterFactory()).build()
    private lateinit var useCase: KitchenUpdateItemStatusUseCaseImpl
    private var nowMs = 1_000_000L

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
                name = "Kitchen",
                deviceType = "KITCHEN",
                role = "KITCHEN",
                kitchenStationCode = "HOT",
                isActive = true,
                registeredAt = null,
                appVersion = "1",
            ),
        )
        seedItem()
        val syncEngine = SyncEngine(
            database = db,
            outboxDao = db.outboxDao(),
            localOrderDao = db.localOrderDao(),
            kitchenItemDao = db.kitchenItemDao(),
            syncStateDao = db.syncStateDao(),
            httpSender = OutboxHttpSender(api, moshi, NetworkErrorMapper(moshi)),
            kitchenPayloadFactory = KitchenStatusPayloadFactory(moshi),
            clock = SyncClock { nowMs },
        )
        useCase = KitchenUpdateItemStatusUseCaseImpl(
            database = db,
            kitchenItemDao = db.kitchenItemDao(),
            outboxDao = db.outboxDao(),
            deviceDao = db.registeredDeviceDao(),
            payloadFactory = KitchenStatusPayloadFactory(moshi),
            syncEngine = syncEngine,
            syncCoordinator = io.mockk.mockk(relaxed = true),
        )
    }

    @After
    fun tearDown() {
        db.close()
    }

    private suspend fun seedItem(
        taskId: String = "item-1",
        orderItemId: String = "oi-1",
        stationCode: String = "HOT",
        status: String = "NEW",
    ) {
        db.kitchenItemDao().upsert(
            KitchenItemEntity(
                taskId = taskId,
                orderItemId = orderItemId,
                orderId = "ord-1",
                orderNumber = 7,
                productName = "Борщ",
                quantity = 1,
                comment = "",
                stationCode = stationCode,
                serverStatus = status,
                localDesiredStatus = null,
                createdAt = "2026-11-30T12:00:00Z",
                updatedAtEpochMs = 1L,
                cachedAtEpochMs = 1L,
            ),
        )
    }

    @Test
    fun offlineUpdate_persistsOutboxAndLocalDesiredAtomically() = runBlocking {
        coEvery { api.updateKitchenTaskStatus(any(), any()) } throws SocketTimeoutException("t")
        val result = useCase.execute("item-1", KitchenItemStatus.PREPARING)
        assertTrue(result is KitchenUpdateResult.UnknownResult || result is KitchenUpdateResult.AwaitingSync)

        val ops = db.outboxDao().getByEntityId("item-1")
        assertEquals(1, ops.size)
        assertEquals(OutboxOperationType.KITCHEN_ITEM_STATUS, ops[0].operationType)
        assertEquals("PREPARING", db.kitchenItemDao().getById("item-1")!!.localDesiredStatus)
        assertEquals("NEW", db.kitchenItemDao().getById("item-1")!!.serverStatus)
    }

    @Test
    fun enqueue_setsTargetKindKitchenTask() = runBlocking {
        coEvery { api.updateKitchenTaskStatus(any(), any()) } throws SocketTimeoutException("t")
        useCase.execute("item-1", KitchenItemStatus.PREPARING)
        val op = db.outboxDao().getByEntityId("item-1").single()
        assertEquals(OutboxTargetKind.KITCHEN_TASK, op.targetKind)
    }

    @Test
    fun twoTasksSameOrderItem_independentChains() = runBlocking {
        seedItem(taskId = "task-a", orderItemId = "oi-shared", stationCode = "HOT")
        seedItem(taskId = "task-b", orderItemId = "oi-shared", stationCode = "HOT")
        coEvery { api.updateKitchenTaskStatus(any(), any()) } throws SocketTimeoutException("t")
        useCase.execute("task-a", KitchenItemStatus.PREPARING)
        useCase.execute("task-b", KitchenItemStatus.PREPARING)
        val opsA = db.outboxDao().getByEntityId("task-a")
        val opsB = db.outboxDao().getByEntityId("task-b")
        assertEquals(1, opsA.size)
        assertEquals(1, opsB.size)
        assertEquals(OutboxTargetKind.KITCHEN_TASK, opsA.single().targetKind)
        assertEquals(OutboxTargetKind.KITCHEN_TASK, opsB.single().targetKind)
        assertNull(opsA.single().dependsOnOperationId)
        assertNull(opsB.single().dependsOnOperationId)
    }

    @Test
    fun twoActions_createTwoOpsWithDependsOn() = runBlocking {
        coEvery { api.updateKitchenTaskStatus(any(), any()) } throws SocketTimeoutException("t")
        useCase.execute("item-1", KitchenItemStatus.PREPARING)
        useCase.execute("item-1", KitchenItemStatus.READY)
        val ops = db.outboxDao().getByEntityId("item-1")
            .filter { it.operationType == OutboxOperationType.KITCHEN_ITEM_STATUS }
            .sortedBy { it.createdAtEpochMs }
        assertEquals(2, ops.size)
        assertNotEquals(ops[0].operationId, ops[1].operationId)
        assertNull(ops[0].dependsOnOperationId)
        assertEquals(ops[0].operationId, ops[1].dependsOnOperationId)
        assertEquals("READY", db.kitchenItemDao().getById("item-1")!!.localDesiredStatus)
    }

    @Test
    fun secondOp_notSentUntilFirstConfirmed() = runBlocking {
        coEvery { api.updateKitchenTaskStatus(any(), any()) } throws SocketTimeoutException("t")
        useCase.execute("item-1", KitchenItemStatus.PREPARING)
        useCase.execute("item-1", KitchenItemStatus.READY)
        coVerify(exactly = 1) { api.updateKitchenTaskStatus(any(), any()) }
        assertEquals(
            OutboxStatus.UNKNOWN_RESULT,
            db.outboxDao().getByEntityId("item-1").minByOrNull { it.createdAtEpochMs }!!.status,
        )
        assertEquals(
            OutboxStatus.PENDING,
            db.outboxDao().getByEntityId("item-1").maxByOrNull { it.createdAtEpochMs }!!.status,
        )
    }

    @Test
    fun firstConflict_blocksDependent() = runBlocking {
        coEvery { api.updateKitchenTaskStatus(any(), any()) } returns Response.error(
            409,
            """{"error":{"code":"ORDER_STATE_ERROR","message":"x"}}"""
                .toResponseBody("application/json".toMediaType()),
        )
        assertNull(useCase.enqueueIfNeeded("item-1", KitchenItemStatus.PREPARING).error)
        assertNull(useCase.enqueueIfNeeded("item-1", KitchenItemStatus.READY).error)
        useCase.execute("item-1", KitchenItemStatus.PREPARING)
        val ops = db.outboxDao().getByEntityId("item-1").sortedBy { it.createdAtEpochMs }
        assertEquals(OutboxStatus.CONFLICT, ops[0].status)
        assertEquals(OutboxStatus.CONFLICT, ops[1].status)
    }

    @Test
    fun doubleTap_reusesSameOperation() = runBlocking {
        coEvery { api.updateKitchenTaskStatus(any(), any()) } throws SocketTimeoutException("t")
        useCase.execute("item-1", KitchenItemStatus.PREPARING)
        val firstId = db.outboxDao().getByEntityId("item-1").single().operationId
        useCase.execute("item-1", KitchenItemStatus.PREPARING)
        assertEquals(1, db.outboxDao().getByEntityId("item-1").size)
        assertEquals(firstId, db.outboxDao().getByEntityId("item-1").single().operationId)
    }

    @Test
    fun payloadHash_checkedBeforeHttp() = runBlocking {
        assertNull(useCase.enqueueIfNeeded("item-1", KitchenItemStatus.PREPARING).error)
        val op = db.outboxDao().getByEntityId("item-1").single()
        val tampered = op.payload.replace("PREPARING", "READY")
        db.openHelper.writableDatabase.execSQL(
            "UPDATE outbox_operation SET payload = ? WHERE operationId = ?",
            arrayOf(tampered, op.operationId),
        )
        useCase.execute("item-1", KitchenItemStatus.PREPARING)
        coVerify(exactly = 0) { api.updateKitchenTaskStatus(any(), any()) }
    }

    @Test
    fun confirmed_updatesServerStatusAtomically() = runBlocking {
        coEvery { api.updateKitchenTaskStatus(any(), any()) } returns Response.success(
            KitchenItemDto(
                id = "item-1",
                taskId = "item-1",
                orderItemId = "oi-1",
                orderId = "ord-1",
                orderNumber = 7,
                productName = "Борщ",
                quantity = 1,
                status = "PREPARING",
                kitchenStationCode = "HOT",
                createdAt = "t",
            ),
        )
        val result = useCase.execute("item-1", KitchenItemStatus.PREPARING)
        assertTrue(result is KitchenUpdateResult.Confirmed)
        assertEquals("PREPARING", db.kitchenItemDao().getById("item-1")!!.serverStatus)
        assertEquals(OutboxStatus.CONFIRMED, db.outboxDao().getByEntityId("item-1").single().status)
    }

    @Test
    fun unknownResult_retriesSameUuidAndPayload() = runBlocking {
        coEvery { api.updateKitchenTaskStatus(any(), any()) } throws SocketTimeoutException("t")
        useCase.execute("item-1", KitchenItemStatus.PREPARING)
        val first = db.outboxDao().getByEntityId("item-1").single()
        nowMs = (first.nextRetryAtEpochMs ?: nowMs) + 1
        coEvery { api.updateKitchenTaskStatus(any(), any()) } returns Response.success(
            KitchenItemDto(
                id = "item-1",
                taskId = "item-1",
                orderItemId = "oi-1",
                orderId = "ord-1",
                orderNumber = 7,
                productName = "Борщ",
                quantity = 1,
                status = "PREPARING",
                kitchenStationCode = "HOT",
                createdAt = "t",
            ),
        )
        useCase.execute("item-1", KitchenItemStatus.PREPARING)
        val second = db.outboxDao().getByEntityId("item-1").single()
        assertEquals(first.operationId, second.operationId)
        assertEquals(first.payload, second.payload)
        assertEquals(OutboxStatus.CONFIRMED, second.status)
    }

    @Test
    fun missingCache_doesNotCreateOutbox() = runBlocking {
        db.kitchenItemDao().delete("item-1")
        val err = useCase.enqueueIfNeeded("item-1", KitchenItemStatus.PREPARING)
        assertNotNull(err.error)
        assertTrue(db.outboxDao().getByEntityId("item-1").isEmpty())
    }
}