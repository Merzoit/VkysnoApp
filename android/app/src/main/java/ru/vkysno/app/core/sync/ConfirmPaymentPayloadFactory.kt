package ru.vkysno.app.core.sync

import com.squareup.moshi.Moshi
import ru.vkysno.app.data.remote.dto.ConfirmPaymentRequestDto
import ru.vkysno.app.domain.model.ConfirmPaymentDraft
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Builds the exact REST JSON body for ORDER_CONFIRM_PAYMENT once at enqueue time.
 */
@Singleton
class ConfirmPaymentPayloadFactory @Inject constructor(
    moshi: Moshi,
) {
    private val adapter = moshi.adapter(ConfirmPaymentRequestDto::class.java)

    fun toDto(draft: ConfirmPaymentDraft): ConfirmPaymentRequestDto =
        ConfirmPaymentRequestDto(
            operationId = draft.operationId,
            paymentMethod = draft.paymentMethod,
            paymentReference = draft.paymentReference,
            paidAt = draft.paidAt,
        )

    fun toJson(draft: ConfirmPaymentDraft): String = adapter.toJson(toDto(draft))

    fun fromJson(payload: String): ConfirmPaymentRequestDto? = adapter.fromJson(payload)
}
