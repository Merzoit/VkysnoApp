package ru.vkysno.app.core.database

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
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
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class OfflineSyncRoomTest {

    private lateinit var db: VkysnoDatabase
    private lateinit var menuDao: MenuCacheDao
    private lateinit var orderDao: LocalOrderDao
    private lateinit var outboxDao: OutboxDao
    private lateinit var syncStateDao: SyncStateDao
    private lateinit var deviceDao: RegisteredDeviceDao

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, VkysnoDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        menuDao = db.menuCacheDao()
        orderDao = db.localOrderDao()
        outboxDao = db.outboxDao()
        syncStateDao = db.syncStateDao()
        deviceDao = db.registeredDeviceDao()
    }

    @After
    @Throws(IOException::class)
    fun tearDown() {
        db.close()
    }

    @Test
    fun menuCache_createAndRead() = runBlocking {
        seedMenu()
        assertEquals(1, menuDao.getCategories().size)
        assertEquals(2, menuDao.getProducts().size)
        assertEquals(2, menuDao.getProductsByCategory("cat-1").size)
        assertEquals(35000L, menuDao.getProduct("prod-1")!!.priceKopecks)
        assertEquals("HOT", menuDao.getStation("st-hot")!!.code)
    }

    @Test
    fun menuCache_replaceWithoutDuplicates() = runBlocking {
        seedMenu()
        val now = 2_000L
        menuDao.replaceMenuCache(
            stations = listOf(
                KitchenStationEntity("st-hot", "HOT", "Hot", 1, true, now),
            ),
            categories = listOf(
                MenuCategoryEntity("cat-1", "Burgers", 1, true, now),
            ),
            products = listOf(
                MenuProductEntity(
                    id = "prod-1",
                    categoryId = "cat-1",
                    name = "Burger v2",
                    description = null,
                    priceKopecks = 36000L,
                    kitchenStationId = "st-hot",
                    kitchenStationCode = "HOT",
                    isActive = true,
                    isAvailable = true,
                    cachedAtEpochMs = now,
                ),
            ),
        )
        assertEquals(1, menuDao.getProducts().size)
        assertEquals("Burger v2", menuDao.getProduct("prod-1")!!.name)
        assertEquals(36000L, menuDao.getProduct("prod-1")!!.priceKopecks)
        assertNull(menuDao.getProduct("prod-2"))
    }

    @Test
    fun menuCache_priceKopecksPreservedExactly() = runBlocking {
        seedMenu(
            price = 12_345_678_901L,
        )
        assertEquals(12_345_678_901L, menuDao.getProduct("prod-1")!!.priceKopecks)
    }

    @Test
    fun localOrder_insertWithItemsTransactionally() = runBlocking {
        val order = sampleOrder()
        val items = listOf(sampleItem(order.orderUuid, "item-1", 15000L))
        orderDao.insertOrderWithItems(order, items)

        val loaded = orderDao.getOrderWithItems(order.orderUuid)
        assertNotNull(loaded)
        assertEquals(LocalOrderSyncStatus.PENDING_SYNC, loaded!!.first.syncStatus)
        assertEquals("UNPAID", loaded.first.paymentStatus)
        assertEquals(1, loaded.second.size)
        assertEquals(15000L, loaded.second[0].unitPriceKopecks)
    }

    @Test
    fun localOrder_snapshotSurvivesCatalogPriceChange() = runBlocking {
        seedMenu(price = 10000L)
        val order = sampleOrder(preview = 10000L)
        orderDao.insertOrderWithItems(
            order,
            listOf(sampleItem(order.orderUuid, "item-1", unitPrice = 10000L)),
        )

        menuDao.replaceMenuCache(
            stations = listOf(
                KitchenStationEntity("st-hot", "HOT", "Hot", 1, true, 3_000L),
            ),
            categories = listOf(
                MenuCategoryEntity("cat-1", "Burgers", 1, true, 3_000L),
            ),
            products = listOf(
                MenuProductEntity(
                    id = "prod-1",
                    categoryId = "cat-1",
                    name = "Burger",
                    description = null,
                    priceKopecks = 99999L,
                    kitchenStationId = "st-hot",
                    kitchenStationCode = "HOT",
                    isActive = true,
                    isAvailable = true,
                    cachedAtEpochMs = 3_000L,
                ),
            ),
        )

        val item = orderDao.getItems(order.orderUuid).single()
        assertEquals(10000L, item.unitPriceKopecks)
        assertEquals("Burger", item.productNameSnapshot)
        assertEquals(99999L, menuDao.getProduct("prod-1")!!.priceKopecks)
    }

    @Test
    fun outbox_insertAndRead() = runBlocking {
        val op = sampleOutbox()
        outboxDao.insert(op)
        val loaded = outboxDao.getById(op.operationId)!!
        assertEquals(OutboxOperationType.ORDER_CREATE, loaded.operationType)
        assertEquals(op.payload, loaded.payload)
        assertEquals(op.payloadHash, loaded.payloadHash)
        assertEquals(1, outboxDao.countPendingOperations())
    }

    @Test
    fun outbox_earliestActiveLease_picksMinimumFuture() = runBlocking {
        val now = 10_000L
        outboxDao.insert(
            sampleOutbox(id = "lease-far").copy(
                status = OutboxStatus.IN_PROGRESS,
                leaseUntilEpochMs = now + 60_000L,
            ),
        )
        outboxDao.insert(
            sampleOutbox(id = "lease-near").copy(
                status = OutboxStatus.IN_PROGRESS,
                leaseUntilEpochMs = now + 5_000L,
            ),
        )
        outboxDao.insert(
            sampleOutbox(id = "lease-expired").copy(
                status = OutboxStatus.IN_PROGRESS,
                leaseUntilEpochMs = now - 1L,
            ),
        )
        outboxDao.insert(
            sampleOutbox(id = "retry").copy(
                status = OutboxStatus.RETRY_WAIT,
                nextRetryAtEpochMs = now + 3_000L,
            ),
        )
        assertEquals(now + 5_000L, outboxDao.getEarliestActiveLeaseUntilEpochMs(now))
        assertEquals(now + 3_000L, outboxDao.getEarliestNextRetryAtEpochMs(now))
        assertTrue(outboxDao.getReadyToSend(now).isEmpty())
        assertEquals(4, outboxDao.countPendingOperations())
    }

    @Test
    fun outbox_leaseBoundary_equalNow_isStaleNotActive() = runBlocking {
        val now = 50_000L
        val payload = """{"boundary":true}"""
        val hash = "hash-boundary"
        outboxDao.insert(
            sampleOutbox(id = "lease-eq", payload = payload, hash = hash).copy(
                status = OutboxStatus.IN_PROGRESS,
                claimedAtEpochMs = now - 1_000L,
                claimedBy = "dead",
                leaseUntilEpochMs = now,
            ),
        )

        assertNull(outboxDao.getEarliestActiveLeaseUntilEpochMs(now))
        assertEquals(1, outboxDao.getStaleInProgress(now).size)

        val recovered = outboxDao.recoverStaleInProgress(now)
        assertEquals(1, recovered)
        val op = outboxDao.getById("lease-eq")!!
        assertEquals(OutboxStatus.UNKNOWN_RESULT, op.status)
        assertEquals("lease-eq", op.operationId)
        assertEquals(payload, op.payload)
        assertEquals(hash, op.payloadHash)
        assertNull(op.leaseUntilEpochMs)
        assertNull(op.claimedBy)
    }

    @Test
    fun outbox_leaseBoundary_lessThanNow_recovers() = runBlocking {
        val now = 50_000L
        outboxDao.insert(
            sampleOutbox(id = "lease-lt").copy(
                status = OutboxStatus.IN_PROGRESS,
                leaseUntilEpochMs = now - 1L,
            ),
        )
        assertEquals(1, outboxDao.recoverStaleInProgress(now))
        assertEquals(OutboxStatus.UNKNOWN_RESULT, outboxDao.getById("lease-lt")!!.status)
    }

    @Test
    fun outbox_leaseBoundary_greaterThanNow_notRecovered() = runBlocking {
        val now = 50_000L
        outboxDao.insert(
            sampleOutbox(id = "lease-gt").copy(
                status = OutboxStatus.IN_PROGRESS,
                claimedBy = "alive",
                leaseUntilEpochMs = now + 1L,
            ),
        )
        assertEquals(now + 1L, outboxDao.getEarliestActiveLeaseUntilEpochMs(now))
        assertTrue(outboxDao.getStaleInProgress(now).isEmpty())
        assertEquals(0, outboxDao.recoverStaleInProgress(now))
        val op = outboxDao.getById("lease-gt")!!
        assertEquals(OutboxStatus.IN_PROGRESS, op.status)
        assertEquals("alive", op.claimedBy)
        assertEquals(now + 1L, op.leaseUntilEpochMs)
    }

    @Test
    fun outbox_operationIdUnique() = runBlocking {
        outboxDao.insert(sampleOutbox(id = "op-1"))
        try {
            outboxDao.insert(sampleOutbox(id = "op-1", payload = """{"other":true}"""))
            fail("Expected unique constraint failure")
        } catch (_: Exception) {
            // SQLiteConstraintException (or wrapped)
        }
        assertEquals("""{"a":1}""", outboxDao.getById("op-1")!!.payload)
    }

    @Test
    fun outbox_claimBlockedUntilDependencyConfirmed() = runBlocking {
        val create = sampleOutbox(id = "create-1", type = OutboxOperationType.ORDER_CREATE)
        val payment = sampleOutbox(
            id = "pay-1",
            type = OutboxOperationType.ORDER_CONFIRM_PAYMENT,
            dependsOn = "create-1",
            payload = """{"operation_id":"pay-1"}""",
            hash = "hash-pay",
        )
        outboxDao.insert(create)
        outboxDao.insert(payment)

        val now = 10_000L
        assertNull(outboxDao.tryClaim("pay-1", now, "worker-a", now + 60_000L))
        assertEquals(OutboxStatus.PENDING, outboxDao.getById("pay-1")!!.status)

        assertNotNull(outboxDao.tryClaim("create-1", now, "worker-a", now + 60_000L))
        outboxDao.updateState(
            operationId = "create-1",
            status = OutboxStatus.CONFIRMED,
            retryCount = 0,
            nextRetryAtEpochMs = null,
            lastError = null,
            serverResult = """{"ok":true}""",
            claimedAtEpochMs = null,
            claimedBy = null,
            leaseUntilEpochMs = null,
        )

        val claimedPay = outboxDao.tryClaim("pay-1", now + 1, "worker-a", now + 60_000L)
        assertNotNull(claimedPay)
        assertEquals(OutboxStatus.IN_PROGRESS, claimedPay!!.status)
    }

    @Test
    fun outbox_atomicClaimSucceedsOnce() = runBlocking {
        outboxDao.insert(sampleOutbox(id = "op-claim"))
        val now = 5_000L
        val first = outboxDao.tryClaim("op-claim", now, "worker-1", now + 60_000L)
        assertNotNull(first)
        assertEquals("worker-1", first!!.claimedBy)
        assertEquals(OutboxStatus.IN_PROGRESS, first.status)

        val second = outboxDao.tryClaim("op-claim", now + 1, "worker-2", now + 60_000L)
        assertNull(second)
        assertEquals("worker-1", outboxDao.getById("op-claim")!!.claimedBy)
    }

    @Test
    fun outbox_unknownResultAllowsReclaimSamePayload() = runBlocking {
        outboxDao.insert(sampleOutbox(id = "op-unk"))
        val now = 1_000L
        assertNotNull(outboxDao.tryClaim("op-unk", now, "w1", now + 60_000L))
        outboxDao.updateState(
            operationId = "op-unk",
            status = OutboxStatus.UNKNOWN_RESULT,
            retryCount = 1,
            nextRetryAtEpochMs = null,
            lastError = "timeout",
            serverResult = null,
            claimedAtEpochMs = null,
            claimedBy = null,
            leaseUntilEpochMs = null,
        )

        val again = outboxDao.tryClaim("op-unk", now + 10, "w2", now + 70_000L)
        assertNotNull(again)
        assertEquals("op-unk", again!!.operationId)
        assertEquals("""{"a":1}""", again.payload)
        assertEquals("hash-a", again.payloadHash)
        assertEquals(OutboxStatus.IN_PROGRESS, again.status)
    }

    @Test
    fun room_persistsAcrossReopen() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "persist-test-${System.nanoTime()}.db"
        val first = Room.databaseBuilder(context, VkysnoDatabase::class.java, name)
            .allowMainThreadQueries()
            .build()
        first.registeredDeviceDao().upsert(
            RegisteredDeviceEntity(
                id = "dev-1",
                name = "Operator",
                deviceType = "OPERATOR",
                role = "OPERATOR",
                kitchenStationCode = null,
                isActive = true,
                registeredAt = "2026-01-01T00:00:00Z",
                appVersion = "1.0.0",
            ),
        )
        first.outboxDao().insert(sampleOutbox(id = "persist-op"))
        first.syncStateDao().upsert(SyncStateEntity(syncEnabled = true))
        first.close()

        val second = Room.databaseBuilder(context, VkysnoDatabase::class.java, name)
            .allowMainThreadQueries()
            .build()
        try {
            assertEquals("dev-1", second.registeredDeviceDao().get()!!.id)
            assertEquals("persist-op", second.outboxDao().getById("persist-op")!!.operationId)
            assertTrue(second.syncStateDao().get()!!.syncEnabled)
        } finally {
            second.close()
            context.deleteDatabase(name)
        }
    }

    @Test
    fun migration_1_to_2_preservesRegisteredDevice() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "migrate-test-${System.nanoTime()}.db"

        // Create v1 schema manually and insert device row.
        context.deleteDatabase(name)
        val v1 = context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null)
        createV1Schema(v1)
        v1.execSQL(
            """
            INSERT INTO registered_device
            (id, name, deviceType, role, kitchenStationCode, isActive, registeredAt, appVersion)
            VALUES ('dev-keep', 'Pad', 'OPERATOR', 'OPERATOR', NULL, 1, 't', '1.0.0')
            """.trimIndent(),
        )
        v1.version = 1
        v1.close()

        val migrated = Room.databaseBuilder(context, VkysnoDatabase::class.java, name)
            .addMigrations(*Migrations.ALL)
            .allowMainThreadQueries()
            .build()
        try {
            val device = migrated.registeredDeviceDao().get()
            assertNotNull(device)
            assertEquals("dev-keep", device!!.id)
            assertEquals("OPERATOR", device.role)

            // New tables usable after migration 1→2→3.
            migrated.syncStateDao().upsert(SyncStateEntity())
            assertNotNull(migrated.syncStateDao().get())
            migrated.outboxDao().insert(sampleOutbox(id = "after-mig"))
            assertEquals("after-mig", migrated.outboxDao().getById("after-mig")!!.operationId)
            migrated.kitchenItemDao().upsert(
                KitchenItemEntity(
                    taskId = "task-mig",
                    orderItemId = "oi-mig",
                    orderId = "ord",
                    orderNumber = 1,
                    productName = "X",
                    quantity = 1,
                    comment = "",
                    stationCode = "HOT",
                    serverStatus = "NEW",
                    localDesiredStatus = null,
                    createdAt = "t",
                    updatedAtEpochMs = 1L,
                    cachedAtEpochMs = 1L,
                ),
            )
            assertEquals("task-mig", migrated.kitchenItemDao().getById("task-mig")!!.taskId)
        } finally {
            migrated.close()
            context.deleteDatabase(name)
        }
    }

    @Test
    fun migration_3_to_4_preservesOutboxLegacyItem() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "migrate-34-${System.nanoTime()}.db"
        context.deleteDatabase(name)

        val config = SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(name)
            .callback(
                object : SupportSQLiteOpenHelper.Callback(1) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        db.execSQL(
                            """
                            CREATE TABLE IF NOT EXISTS `registered_device` (
                              `id` TEXT NOT NULL,
                              `name` TEXT NOT NULL,
                              `deviceType` TEXT NOT NULL,
                              `role` TEXT NOT NULL,
                              `kitchenStationCode` TEXT,
                              `isActive` INTEGER NOT NULL,
                              `registeredAt` TEXT,
                              `appVersion` TEXT,
                              PRIMARY KEY(`id`)
                            )
                            """.trimIndent(),
                        )
                    }

                    override fun onUpgrade(
                        db: SupportSQLiteDatabase,
                        oldVersion: Int,
                        newVersion: Int,
                    ) = Unit
                },
            )
            .build()
        val helper = FrameworkSQLiteOpenHelperFactory().create(config)
        val sqlite = helper.writableDatabase
        Migrations.MIGRATION_1_2.migrate(sqlite)
        Migrations.MIGRATION_2_3.migrate(sqlite)
        sqlite.execSQL("PRAGMA user_version = 3")

        val kitchenPayload = """{"status":"PREPARING","operation_id":"legacy-op-1"}"""
        sqlite.execSQL(
            """
            INSERT INTO outbox_operation (
              operationId, deviceId, operationType, entityId, payload, payloadHash,
              createdAtEpochMs, retryCount, status
            ) VALUES (
              'legacy-op-1', 'dev-1', 'KITCHEN_ITEM_STATUS', 'oi-legacy', ?, 'hash-legacy', 1, 0, 'PENDING'
            )
            """.trimIndent(),
            arrayOf(kitchenPayload),
        )
        sqlite.execSQL(
            """
            INSERT INTO kitchen_item_cache (
              itemId, orderId, orderNumber, productName, quantity, comment, stationCode,
              serverStatus, localDesiredStatus, createdAt, updatedAtEpochMs, cachedAtEpochMs
            ) VALUES (
              'item-legacy', 'ord-1', 1, 'Soup', 1, '', 'HOT', 'NEW', NULL, 't', 1, 1
            )
            """.trimIndent(),
        )
        helper.close()

        val migrated = Room.databaseBuilder(context, VkysnoDatabase::class.java, name)
            .addMigrations(Migrations.MIGRATION_3_4, Migrations.MIGRATION_4_5)
            .allowMainThreadQueries()
            .build()
        try {
            val op = migrated.outboxDao().getById("legacy-op-1")!!
            assertEquals(OutboxTargetKind.LEGACY_ITEM, op.targetKind)
            assertEquals("oi-legacy", op.entityId)
            assertNull(migrated.kitchenItemDao().getById("item-legacy"))
            migrated.kitchenItemDao().upsert(
                KitchenItemEntity(
                    taskId = "task-new",
                    orderItemId = "oi-legacy",
                    orderId = "ord-1",
                    orderNumber = 1,
                    productName = "Soup",
                    quantity = 1,
                    comment = "",
                    stationCode = "HOT",
                    serverStatus = "NEW",
                    localDesiredStatus = null,
                    createdAt = "t",
                    updatedAtEpochMs = 1L,
                    cachedAtEpochMs = 1L,
                ),
            )
            assertEquals("task-new", migrated.kitchenItemDao().getById("task-new")!!.taskId)
        } finally {
            migrated.close()
            context.deleteDatabase(name)
        }
    }

    private fun createV1Schema(db: android.database.sqlite.SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `registered_device` (
              `id` TEXT NOT NULL,
              `name` TEXT NOT NULL,
              `deviceType` TEXT NOT NULL,
              `role` TEXT NOT NULL,
              `kitchenStationCode` TEXT,
              `isActive` INTEGER NOT NULL,
              `registeredAt` TEXT,
              `appVersion` TEXT,
              PRIMARY KEY(`id`)
            )
            """.trimIndent(),
        )
    }

    private suspend fun seedMenu(price: Long = 35000L) {
        val now = 1_000L
        menuDao.replaceMenuCache(
            stations = listOf(
                KitchenStationEntity("st-hot", "HOT", "Hot", 1, true, now),
                KitchenStationEntity("st-cold", "COLD", "Cold", 2, true, now),
            ),
            categories = listOf(
                MenuCategoryEntity("cat-1", "Burgers", 1, true, now),
            ),
            products = listOf(
                MenuProductEntity(
                    id = "prod-1",
                    categoryId = "cat-1",
                    name = "Burger",
                    description = "Tasty",
                    priceKopecks = price,
                    kitchenStationId = "st-hot",
                    kitchenStationCode = "HOT",
                    isActive = true,
                    isAvailable = true,
                    cachedAtEpochMs = now,
                ),
                MenuProductEntity(
                    id = "prod-2",
                    categoryId = "cat-1",
                    name = "Salad",
                    description = null,
                    priceKopecks = 100L,
                    kitchenStationId = "st-cold",
                    kitchenStationCode = "COLD",
                    isActive = true,
                    isAvailable = true,
                    cachedAtEpochMs = now,
                ),
            ),
        )
    }

    private fun sampleOrder(
        id: String = "order-1",
        preview: Long = 15000L,
    ) = LocalOrderEntity(
        orderUuid = id,
        serverNumber = null,
        syncStatus = LocalOrderSyncStatus.PENDING_SYNC,
        paymentStatus = "UNPAID",
        previewTotalKopecks = preview,
        serverTotalKopecks = null,
        menuVersion = 3,
        clientCreatedAt = "2026-11-30T12:00:00Z",
        createOperationId = "create-op-$id",
        createPayloadHash = "payload-hash",
        createdAtEpochMs = 1_000L,
        updatedAtEpochMs = 1_000L,
    )

    private fun sampleItem(
        orderUuid: String,
        itemUuid: String,
        unitPrice: Long,
    ) = LocalOrderItemEntity(
        itemUuid = itemUuid,
        orderUuid = orderUuid,
        productId = "prod-1",
        productNameSnapshot = "Burger",
        unitPriceKopecks = unitPrice,
        kitchenStationId = "st-hot",
        kitchenStationCode = "HOT",
        quantity = 1,
        comment = "",
        menuVersion = 3,
    )

    private fun sampleOutbox(
        id: String = "op-1",
        type: OutboxOperationType = OutboxOperationType.ORDER_CREATE,
        dependsOn: String? = null,
        payload: String = """{"a":1}""",
        hash: String = "hash-a",
    ) = OutboxOperationEntity(
        operationId = id,
        deviceId = "dev-1",
        operationType = type,
        entityId = "order-1",
        payload = payload,
        payloadHash = hash,
        createdAtEpochMs = 1_000L,
        dependsOnOperationId = dependsOn,
        status = OutboxStatus.PENDING,
    )
}
