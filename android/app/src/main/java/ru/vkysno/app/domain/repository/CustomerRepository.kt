package ru.vkysno.app.domain.repository

import ru.vkysno.app.core.database.LocalCustomerEntity
import java.time.Instant
import java.time.LocalDate

data class RegisterLocalCustomer(
    /** Generated once by the caller when starting registration, reused on retry. */
    val operationId: String,
    val firstName: String,
    val lastName: String? = null,
    val phone: String,
    val birthDate: LocalDate,
    val email: String? = null,
    val consentAccepted: Boolean,
    val consentVersion: String,
    val acceptedAt: Instant,
    val marketingConsent: Boolean? = null,
    val operatorId: String? = null,
)

interface CustomerRepository {
    suspend fun register(input: RegisterLocalCustomer): LocalCustomerEntity
    suspend fun get(localId: String): LocalCustomerEntity?
    suspend fun retryMatch(localId: String): Boolean
    suspend fun qrForDisplay(localId: String): String?
}
