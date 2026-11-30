package ru.vkysno.app.feature.operator

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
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
import ru.vkysno.app.core.database.LocalOrderEntity
import ru.vkysno.app.core.database.LocalOrderItemEntity
import ru.vkysno.app.core.database.LocalOrderSyncStatus
import ru.vkysno.app.core.database.OutboxOperationEntity
import ru.vkysno.app.core.database.OutboxOperationType
import ru.vkysno.app.core.database.OutboxStatus
import ru.vkysno.app.core.database.VkysnoDatabase
import ru.vkysno.app.core.sync.OutboxPayloadHasher

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class OperatorSessionRestorerTest {

    private lateinit var db: VkysnoDatabase
    private lateinit var session: OperatorSession
    private lateinit var restorer: OperatorSessionRestorer
    private val moshi = Moshi.Builder().addLast(KotlinJsonAdapterFactory()).build()

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, VkysnoDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        session = OperatorSession()
        restorer = OperatorSessionRestorer(
            localOrderDao = db.localOrderDao(),
            outboxDao = db.outboxDao(),
            operatorSession = session,
            moshi = moshi,
        )
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun restoresPendingSyncOrderWithoutMintingUuids() = runBlocking {
        val now = 10L
        db.localOrderDao().insertOrder(
            LocalOrderEntity(
                orderUuid = "ord-restore",
                serverNumber = null,
                syncStatus = LocalOrderSyncStatus.PENDING_SYNC,
                paymentStatus = "UNPAID",
                previewTotalKopecks = 5000,
                serverTotalKopecks = null,
                menuVersion = 2,
                clientCreatedAt = "2026-11-30T10:00:00Z",
                createOperationId = "op-restore",
                createPayloadHash = "abc",
                createdAtEpochMs = now,
                updatedAtEpochMs = now,
            ),
        )
        db.localOrderDao().insertItems(
            listOf(
                LocalOrderItemEntity(
                    itemUuid = "item-1",
                    orderUuid = "ord-restore",
                    productId = "p1",
                    productNameSnapshot = "Tea",
                    unitPriceKopecks = 5000,
                    kitchenStationId = "HOT",
                    kitchenStationCode = "HOT",
                    quantity = 1,
                    comment = "",
                    menuVersion = 2,
                ),
            ),
        )
        val payload = """{"operation_id":"op-restore","id":"ord-restore"}"""
        db.outboxDao().insert(
            OutboxOperationEntity(
                operationId = "op-restore",
                deviceId = "dev",
                operationType = OutboxOperationType.ORDER_CREATE,
                entityId = "ord-restore",
                payload = payload,
                payloadHash = OutboxPayloadHasher.sha256Hex(payload),
                createdAtEpochMs = now,
                status = OutboxStatus.PENDING,
            ),
        )

        restorer.hydrateIfNeeded()

        val pending = session.pending.value
        assertNotNull(pending)
        assertEquals("ord-restore", pending!!.orderId)
        assertEquals("op-restore", pending.createOperationId)
        assertTrue(pending.awaitingSync)
        assertNull(pending.createdOrder)
        assertEquals(1, pending.frozenCart.lines.size)
        assertEquals("Tea", pending.frozenCart.lines[0].productName)

        // Second hydrate must not replace / mint.
        restorer.hydrateIfNeeded()
        assertEquals("ord-restore", session.pending.value!!.orderId)
        assertEquals("op-restore", session.pending.value!!.createOperationId)
    }

    @Test
    fun restoresSyncedUnpaidWithServerNumber() = runBlocking {
        val now = 10L
        db.localOrderDao().insertOrder(
            LocalOrderEntity(
                orderUuid = "ord-s",
                serverNumber = 99,
                syncStatus = LocalOrderSyncStatus.SYNCED,
                paymentStatus = "UNPAID",
                previewTotalKopecks = 1000,
                serverTotalKopecks = 1000,
                menuVersion = 1,
                clientCreatedAt = "t",
                createOperationId = "op-s",
                createPayloadHash = "h",
                createdAtEpochMs = now,
                updatedAtEpochMs = now,
            ),
        )
        db.outboxDao().insert(
            OutboxOperationEntity(
                operationId = "op-s",
                deviceId = "dev",
                operationType = OutboxOperationType.ORDER_CREATE,
                entityId = "ord-s",
                payload = "{}",
                payloadHash = "h",
                createdAtEpochMs = now,
                status = OutboxStatus.CONFIRMED,
            ),
        )

        restorer.hydrateIfNeeded()
        assertEquals(99L, session.pending.value!!.createdOrder!!.number)
        assertEquals(false, session.pending.value!!.awaitingSync)
    }
}
