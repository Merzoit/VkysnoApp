package ru.vkysno.app.core.database

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Update

enum class CustomerSyncStatus { PENDING, SYNCED, MATCH_REQUIRED, QR_PENDING, CONFLICT, FAILED }

@Entity(tableName = "local_customer", indices = [Index("serverId"), Index("operationId", unique = true)])
data class LocalCustomerEntity(
    @PrimaryKey val localId: String,
    val deviceId: String,
    val operationId: String,
    val serverId: String?,
    val firstName: String,
    val lastName: String?,
    val phone: String,
    val birthDate: String,
    val email: String?,
    val phoneVerified: Boolean,
    val emailVerified: Boolean,
    val customerStatus: String,
    val syncStatus: String,
    val matchRequestId: String?,
    val encryptedQr: String,
    val qrValid: Boolean,
    val createdAtEpochMs: Long,
    val updatedAtEpochMs: Long,
    val lastSyncError: String?,
)

@Entity(
    tableName = "local_customer_consent",
    primaryKeys = ["localId", "kind"],
    foreignKeys = [ForeignKey(
        entity = LocalCustomerEntity::class, parentColumns = ["localId"], childColumns = ["localId"],
        onDelete = ForeignKey.CASCADE,
    )],
)
data class LocalCustomerConsentEntity(
    val localId: String,
    val kind: String,
    val version: String?,
    val source: String,
    val accepted: Boolean,
    val acceptedAtEpochMs: Long,
    val operatorId: String?,
)

@Dao
interface LocalCustomerDao {
    @Insert suspend fun insert(customer: LocalCustomerEntity)
    @Insert suspend fun insertConsents(consents: List<LocalCustomerConsentEntity>)
    @Update suspend fun update(customer: LocalCustomerEntity): Int
    @Query("SELECT * FROM local_customer WHERE localId = :localId")
    suspend fun get(localId: String): LocalCustomerEntity?
    @Query("SELECT * FROM local_customer WHERE operationId = :operationId")
    suspend fun byOperation(operationId: String): LocalCustomerEntity?
    @Query("SELECT * FROM local_customer_consent WHERE localId = :localId ORDER BY kind")
    suspend fun consents(localId: String): List<LocalCustomerConsentEntity>
}
