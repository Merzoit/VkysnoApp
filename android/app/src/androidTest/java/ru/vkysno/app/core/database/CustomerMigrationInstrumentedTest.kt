package ru.vkysno.app.core.database

import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import ru.vkysno.app.core.security.CustomerSecrets
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class CustomerMigrationInstrumentedTest {
    @Test
    fun exportedV4MigratesAndCustomerQrUsesAndroidKeystore() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val name = "stage53-${UUID.randomUUID()}.db"
        val file = context.getDatabasePath(name)
        file.parentFile?.mkdirs()
        val schema = instrumentation.context.assets
            .open("ru.vkysno.app.core.database.VkysnoDatabase/4.json")
            .bufferedReader().use { JSONObject(it.readText()).getJSONObject("database") }
        SQLiteDatabase.openOrCreateDatabase(file, null).use { sql ->
            val entities = schema.getJSONArray("entities")
            for (i in 0 until entities.length()) {
                val entity = entities.getJSONObject(i)
                val table = entity.getString("tableName")
                sql.execSQL(entity.getString("createSql").replace("${'$'}{TABLE_NAME}", table))
                val indices = entity.getJSONArray("indices")
                for (j in 0 until indices.length()) {
                    sql.execSQL(indices.getJSONObject(j).getString("createSql").replace("${'$'}{TABLE_NAME}", table))
                }
            }
            val setup = schema.getJSONArray("setupQueries")
            for (i in 0 until setup.length()) sql.execSQL(setup.getString(i))
            sql.execSQL("INSERT INTO registered_device VALUES ('pos', 'POS', 'OPERATOR', 'OPERATOR', NULL, 1, NULL, NULL)")
            sql.execSQL("INSERT INTO local_order VALUES ('v4',NULL,'PENDING_SYNC','UNPAID',500,NULL,1,'t','op','digest',1,1)")
            sql.version = 4
        }
        val db = Room.databaseBuilder(context, VkysnoDatabase::class.java, name)
            .addMigrations(Migrations.MIGRATION_4_5).build()
        try {
            assertEquals("pos", db.registeredDeviceDao().get()!!.id)
            assertNull(db.localOrderDao().getOrder("v4")!!.customerLocalId)
            val secrets = CustomerSecrets()
            val qr = secrets.newQr()
            val localId = UUID.randomUUID().toString()
            val envelope = secrets.sealQr(localId, qr)
            assertFalse(envelope.contains(qr))
            assertEquals(qr, CustomerSecrets().openQr(localId, envelope))
            assertTrue(runCatching { secrets.openQr("another-customer", envelope) }.isFailure)
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }
}
