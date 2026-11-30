package ru.vkysno.app.core.sync

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import ru.vkysno.app.core.database.KitchenItemEntity
import ru.vkysno.app.core.database.OutboxOperationEntity
import ru.vkysno.app.core.database.OutboxOperationType
import ru.vkysno.app.core.database.OutboxStatus
import ru.vkysno.app.core.database.OutboxTargetKind
import ru.vkysno.app.core.database.VkysnoDatabase

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class KitchenTaskOutboxLinkerTest {

    private lateinit var db: VkysnoDatabase
    private lateinit var linker: KitchenTaskOutboxLinker

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, VkysnoDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        linker = KitchenTaskOutboxLinker(db.outboxDao(), db.kitchenItemDao())
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun deviceHot_taskHot_uniqueCache_legacyBinds() = runBlocking {
        val hot = seedTask("task-hot", "oi-1", "HOT")
        val op = legacyOp("oi-1")
        assertTrue(linker.legacyBelongsToTask(op, hot, deviceStationCode = "HOT"))
    }

    @Test
    fun deviceHot_taskCold_legacyDoesNotBind() = runBlocking {
        seedTask("task-hot", "oi-1", "HOT")
        val cold = seedTask("task-cold", "oi-2", "COLD")
        val op = legacyOp("oi-2")
        assertFalse(linker.legacyBelongsToTask(op, cold, deviceStationCode = "HOT"))
    }

    @Test
    fun deviceWithoutStation_multiTaskSameOrderItem_legacyDoesNotBind() = runBlocking {
        val hot = seedTask("task-hot", "oi-shared", "HOT")
        seedTask("task-cold", "oi-shared", "COLD")
        val op = legacyOp("oi-shared")
        assertFalse(linker.legacyBelongsToTask(op, hot, deviceStationCode = null))
        assertFalse(linker.legacyBelongsToTask(op, hot, deviceStationCode = ""))
    }

    private suspend fun seedTask(
        taskId: String,
        orderItemId: String,
        station: String,
    ): KitchenItemEntity {
        val entity = KitchenItemEntity(
            taskId = taskId,
            orderItemId = orderItemId,
            orderId = "ord-1",
            orderNumber = 1,
            productName = "Soup",
            quantity = 1,
            comment = "",
            stationCode = station,
            serverStatus = "NEW",
            localDesiredStatus = null,
            createdAt = "t",
            updatedAtEpochMs = 1L,
            cachedAtEpochMs = 1L,
        )
        db.kitchenItemDao().upsert(entity)
        return entity
    }

    private fun legacyOp(orderItemId: String) = OutboxOperationEntity(
        operationId = "op-$orderItemId",
        deviceId = "dev-1",
        operationType = OutboxOperationType.KITCHEN_ITEM_STATUS,
        entityId = orderItemId,
        payload = """{"status":"PREPARING","operation_id":"op-$orderItemId"}""",
        payloadHash = "hash",
        createdAtEpochMs = 1L,
        status = OutboxStatus.PENDING,
        targetKind = OutboxTargetKind.LEGACY_ITEM,
    )
}
