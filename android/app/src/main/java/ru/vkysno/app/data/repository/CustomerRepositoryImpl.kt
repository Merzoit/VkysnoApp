package ru.vkysno.app.data.repository

import androidx.room.withTransaction
import com.squareup.moshi.Moshi
import ru.vkysno.app.core.database.CustomerSyncStatus
import ru.vkysno.app.core.database.LocalCustomerConsentEntity
import ru.vkysno.app.core.database.LocalCustomerEntity
import ru.vkysno.app.core.database.VkysnoDatabase
import ru.vkysno.app.core.database.OutboxOperationEntity
import ru.vkysno.app.core.database.OutboxOperationType
import ru.vkysno.app.core.security.CustomerSecrets
import ru.vkysno.app.core.sync.OutboxPayloadHasher
import ru.vkysno.app.core.work.SyncCoordinator
import ru.vkysno.app.data.remote.dto.CustomerRegistrationDto
import ru.vkysno.app.data.remote.dto.CustomerRegistrationPayload
import ru.vkysno.app.domain.repository.CustomerRepository
import ru.vkysno.app.domain.repository.RegisterLocalCustomer
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class CustomerRepositoryImpl @Inject constructor(
    private val db: VkysnoDatabase,
    private val sync: SyncCoordinator,
    private val secrets: CustomerSecrets,
    moshi: Moshi,
) : CustomerRepository {
    private val adapter = moshi.adapter(CustomerRegistrationDto::class.java)

    override suspend fun register(input: RegisterLocalCustomer): LocalCustomerEntity {
        require(UUID.fromString(input.operationId).toString() == input.operationId) { "Invalid operation ID" }
        require(input.consentAccepted && input.consentVersion.trim().length in 1..64) { "Consent is required" }
        require(input.firstName.trim().length in 1..128 && (input.lastName?.trim()?.length ?: 0) <= 128) {
            "Invalid customer name"
        }
        require(input.birthDate.year >= 1 && !input.birthDate.isAfter(LocalDate.now(ZoneOffset.UTC))) { "Invalid birth date" }
        require(!input.acceptedAt.isAfter(Instant.now())) { "Invalid consent time" }
        val email = input.email?.trim()?.takeIf(String::isNotEmpty)
        require(email == null || (email.length <= 254 && EMAIL.matches(email))) { "Invalid email" }
        val phone = normalizePhone(input.phone)
        val customer = db.withTransaction {
            val device = checkNotNull(db.registeredDeviceDao().get()) { "Device is not registered" }
            require(device.deviceType == "OPERATOR" && device.isActive) { "Operator device required" }
            val previous = db.localCustomerDao().byOperation(input.operationId)
            val localId = previous?.localId ?: UUID.randomUUID().toString()
            val existingOp = db.outboxDao().getById(input.operationId)
            if (previous != null) {
                check(previous.deviceId == device.id && existingOp?.entityId == localId &&
                    existingOp.operationType == OutboxOperationType.CUSTOMER_REGISTER) { "Registration identity conflict" }
                val consents = db.localCustomerDao().consents(localId).associateBy { it.kind }
                val personal = consents["PERSONAL_DATA"]
                check(previous.firstName == input.firstName.trim() &&
                    previous.lastName == input.lastName?.trim()?.takeIf(String::isNotEmpty) &&
                    previous.phone == phone && previous.email == email && previous.birthDate == input.birthDate.toString() &&
                    personal?.version == input.consentVersion.trim() &&
                    personal.acceptedAtEpochMs == input.acceptedAt.toEpochMilli() &&
                    personal.operatorId == input.operatorId && consents["MARKETING"]?.accepted == input.marketingConsent
                ) {
                    "Registration payload conflict"
                }
                return@withTransaction previous
            }
            check(existingOp == null) { "Registration identity conflict" }
            val rawQr = secrets.newQr()
            val body = adapter.toJson(payload(input, localId, rawQr, phone, email))
            val now = System.currentTimeMillis()
            val row = LocalCustomerEntity(
                localId, device.id, input.operationId, null, input.firstName.trim(),
                input.lastName?.trim()?.takeIf(String::isNotEmpty), phone, input.birthDate.toString(), email,
                phoneVerified = false, emailVerified = false, customerStatus = "ACTIVE",
                syncStatus = CustomerSyncStatus.PENDING.name, matchRequestId = null,
                encryptedQr = secrets.sealQr(localId, rawQr), qrValid = true, createdAtEpochMs = now,
                updatedAtEpochMs = now, lastSyncError = null,
            )
            db.localCustomerDao().insert(row)
            db.localCustomerDao().insertConsents(buildList {
                add(LocalCustomerConsentEntity(localId, "PERSONAL_DATA", input.consentVersion.trim(), "POS",
                    true, input.acceptedAt.toEpochMilli(), input.operatorId))
                input.marketingConsent?.let {
                    add(LocalCustomerConsentEntity(localId, "MARKETING", null, "POS", it,
                        input.acceptedAt.toEpochMilli(), input.operatorId))
                }
            })
            db.outboxDao().insert(OutboxOperationEntity(
                operationId = input.operationId, deviceId = device.id,
                operationType = OutboxOperationType.CUSTOMER_REGISTER, entityId = localId,
                payload = secrets.seal(body), payloadHash = OutboxPayloadHasher.sha256Hex(body), createdAtEpochMs = now,
            ))
            row
        }
        sync.requestSyncAfterEnqueue()
        return customer
    }

    override suspend fun get(localId: String): LocalCustomerEntity? =
        db.localCustomerDao().get(localId)?.takeIf { it.deviceId == db.registeredDeviceDao().get()?.id }

    override suspend fun retryMatch(localId: String): Boolean {
        val queued = db.withTransaction {
            val row = get(localId) ?: return@withTransaction false
            val waitingForMatch = row.syncStatus in setOf(CustomerSyncStatus.MATCH_REQUIRED.name, CustomerSyncStatus.QR_PENDING.name)
            val matchedButUnavailable = row.matchRequestId != null && !row.qrValid && row.customerStatus != "DELETED"
            if (!waitingForMatch && !matchedButUnavailable) {
                return@withTransaction false
            }
            db.outboxDao().requeueCustomer(row.operationId) == 1
        }
        if (queued) sync.requestSyncAfterEnqueue()
        return queued
    }

    override suspend fun qrForDisplay(localId: String): String? =
        get(localId)?.takeIf { it.qrValid && it.customerStatus == "ACTIVE" }
            ?.let { secrets.openQr(it.localId, it.encryptedQr) }

    private fun payload(
        input: RegisterLocalCustomer, localId: String, rawQr: String, phone: String, email: String?,
    ) = CustomerRegistrationDto(input.operationId, payload = CustomerRegistrationPayload(
        firstName = input.firstName.trim(), lastName = input.lastName?.trim()?.takeIf(String::isNotEmpty),
        phone = phone, birthDate = input.birthDate.toString(), email = email, qrToken = rawQr,
        localId = localId, consentVersion = input.consentVersion.trim(),
        consentAcceptedAt = Instant.ofEpochMilli(input.acceptedAt.toEpochMilli()).toString(),
        marketingConsent = input.marketingConsent,
    ))

    companion object {
        private val EMAIL = Regex("[^\\s@]+@[^\\s@]+\\.[^\\s@]+")

        fun normalizePhone(value: String): String {
            val trimmed = value.trim()
            require(trimmed.matches(Regex("\\+?[0-9 ()-]+"))) { "Invalid phone" }
            val digits = trimmed.replace(Regex("[ ()-]"), "")
            val normalized = when {
                digits.startsWith("+") -> digits
                digits.length == 10 -> "+7$digits"
                digits.length == 11 && digits.first() in "78" -> "+7${digits.drop(1)}"
                else -> digits
            }
            require(normalized.matches(Regex("\\+[1-9][0-9]{7,14}"))) { "Invalid phone" }
            return normalized
        }
    }
}
