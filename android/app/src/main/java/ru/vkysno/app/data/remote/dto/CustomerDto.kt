package ru.vkysno.app.data.remote.dto

import com.squareup.moshi.Json
import com.squareup.moshi.JsonClass

@JsonClass(generateAdapter = true)
data class CustomerRegistrationDto(
    @Json(name = "operation_id") val operationId: String,
    val type: String = "REGISTER",
    val payload: CustomerRegistrationPayload,
) {
    override fun toString() = "CustomerRegistrationDto"
}

@JsonClass(generateAdapter = true)
data class CustomerRegistrationPayload(
    @Json(name = "first_name") val firstName: String,
    @Json(name = "last_name") val lastName: String? = null,
    val phone: String,
    @Json(name = "birth_date") val birthDate: String,
    val email: String? = null,
    @Json(name = "qr_token") val qrToken: String,
    @Json(name = "local_id") val localId: String,
    @Json(name = "registration_source") val registrationSource: String = "POS",
    @Json(name = "consent_version") val consentVersion: String,
    @Json(name = "consent_source") val consentSource: String = "POS",
    @Json(name = "consent_accepted") val consentAccepted: Boolean = true,
    @Json(name = "consent_accepted_at") val consentAcceptedAt: String,
    @Json(name = "marketing_consent") val marketingConsent: Boolean? = null,
) {
    override fun toString() = "CustomerRegistrationPayload"
}

@JsonClass(generateAdapter = true)
data class CustomerSyncDto(
    val id: String,
    val status: String,
    @Json(name = "qr_status") val qrStatus: String? = null,
    @Json(name = "qr_valid") val qrValid: Boolean,
    @Json(name = "phone_verified") val phoneVerified: Boolean? = null,
    @Json(name = "email_verified") val emailVerified: Boolean? = null,
)

@JsonClass(generateAdapter = true)
data class CustomerQrDto(val id: String, @Json(name = "qr_token") val qrToken: String) {
    override fun toString() = "CustomerQrDto"
}

@JsonClass(generateAdapter = true)
data class CustomerErrorEnvelope(val error: CustomerSyncError)

@JsonClass(generateAdapter = true)
data class CustomerSyncError(val code: String, val details: CustomerMatchDetails? = null)

@JsonClass(generateAdapter = true)
data class CustomerMatchDetails(
    @Json(name = "match_id") val matchId: String? = null,
    val status: String? = null,
)
