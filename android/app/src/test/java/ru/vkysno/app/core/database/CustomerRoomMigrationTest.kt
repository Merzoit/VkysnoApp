package ru.vkysno.app.core.database

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class CustomerRoomMigrationTest {
    @Test
    fun migrationFromExportedVersionFourPreservesDataAndFrozenOutbox() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "v4-${UUID.randomUUID()}.db"
        val file = context.getDatabasePath(name)
        file.parentFile?.mkdirs()
        val schemaFile = sequenceOf(File("schemas"), File("app/schemas"))
            .map { File(it, "ru.vkysno.app.core.database.VkysnoDatabase/4.json") }
            .first { it.isFile }
        val schema = JSONObject(schemaFile.readText()).getJSONObject("database")
        val frozenBody = """{"operation_id":"create-4","id":"order-4"}"""
        SQLiteDatabase.openOrCreateDatabase(file, null).use { sql ->
            val entities = schema.getJSONArray("entities")
            for (index in 0 until entities.length()) {
                val entity = entities.getJSONObject(index)
                val table = entity.getString("tableName")
                sql.execSQL(entity.getString("createSql").replace("${'$'}{TABLE_NAME}", table))
                val indices = entity.getJSONArray("indices")
                for (i in 0 until indices.length()) {
                    sql.execSQL(indices.getJSONObject(i).getString("createSql").replace("${'$'}{TABLE_NAME}", table))
                }
            }
            val setup = schema.getJSONArray("setupQueries")
            for (i in 0 until setup.length()) sql.execSQL(setup.getString(i))
            sql.execSQL("INSERT INTO registered_device VALUES ('pos', 'POS', 'OPERATOR', 'OPERATOR', NULL, 1, NULL, NULL)")
            sql.execSQL("INSERT INTO menu_category_cache VALUES ('main', 'Main', 0, 1, 1)")
            sql.execSQL("INSERT INTO kitchen_task_cache VALUES ('task','item','order-4',1,'Soup',1,'','HOT','NEW',NULL,'t',1,1)")
            sql.execSQL("INSERT INTO local_order VALUES ('order-4',NULL,'PENDING_SYNC','UNPAID',500,NULL,1,'t','create-4','digest',1,1)")
            sql.execSQL("""
                INSERT INTO outbox_operation (operationId, deviceId, operationType, entityId, payload,
                    payloadHash, createdAtEpochMs, retryCount, status, targetKind)
                VALUES ('create-4','pos','ORDER_CREATE','order-4',?,'digest',1,2,'UNKNOWN_RESULT','LEGACY_ITEM')
            """.trimIndent(), arrayOf(frozenBody))
            sql.version = 4
        }
        val migrated = Room.databaseBuilder(context, VkysnoDatabase::class.java, name)
            .addMigrations(Migrations.MIGRATION_4_5).allowMainThreadQueries().build()
        try {
            val order = migrated.localOrderDao().getOrder("order-4")!!
            assertNull(order.customerLocalId)
            assertEquals(500L, order.previewTotalKopecks)
            val op = migrated.outboxDao().getById("create-4")!!
            assertEquals(frozenBody, op.payload)
            assertEquals("digest", op.payloadHash)
            assertEquals(2, op.retryCount)
            assertEquals(OutboxStatus.UNKNOWN_RESULT, op.status)
            assertEquals("pos", migrated.registeredDeviceDao().get()!!.id)
            assertEquals("task", migrated.kitchenItemDao().getById("task")!!.taskId)
            migrated.openHelper.readableDatabase.query("SELECT name FROM menu_category_cache WHERE id = 'main'").use {
                assertTrue(it.moveToFirst())
                assertEquals("Main", it.getString(0))
            }
            assertTrue(migrated.localCustomerDao().consents("missing").isEmpty())
        } finally {
            migrated.close()
            context.deleteDatabase(name)
        }
    }
}
