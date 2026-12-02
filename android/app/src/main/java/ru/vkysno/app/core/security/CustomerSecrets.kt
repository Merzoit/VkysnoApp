package ru.vkysno.app.core.security

import java.security.SecureRandom
import java.util.Base64
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class CustomerSecrets internal constructor(
    private val encrypt: (String) -> EncryptedPayload,
    private val decrypt: (EncryptedPayload) -> String,
) {
    @Inject constructor() : this(DeviceTokenCipher("vkysno_customer_aes"))
    private constructor(cipher: DeviceTokenCipher) : this(cipher::encrypt, cipher::decrypt)
    private val random = SecureRandom()

    fun newQr(): String = Base64.getUrlEncoder().withoutPadding()
        .encodeToString(ByteArray(32).also(random::nextBytes))

    @Synchronized
    fun seal(value: String): String {
        val encrypted = encrypt(value)
        return "gcm1:${encrypted.ivBase64}:${encrypted.ciphertextBase64}"
    }

    fun open(value: String): String {
        val parts = value.split(':', limit = 3)
        require(parts.size == 3 && parts[0] == "gcm1") { "Unsupported customer secret format" }
        return decrypt(EncryptedPayload(ciphertextBase64 = parts[2], ivBase64 = parts[1]))
    }

    fun sealQr(localId: String, qr: String): String = seal("qr:$localId:$qr")

    fun openQr(localId: String, value: String): String {
        val plaintext = open(value)
        val prefix = "qr:$localId:"
        require(plaintext.startsWith(prefix)) { "Customer QR identity mismatch" }
        return plaintext.removePrefix(prefix)
    }

    companion object {
        fun validQr(value: String): Boolean {
            if (!value.matches(Regex("[A-Za-z0-9_-]{43,86}"))) return false
            return runCatching {
                val bytes = Base64.getUrlDecoder().decode(value)
                bytes.size in 32..64 && Base64.getUrlEncoder().withoutPadding().encodeToString(bytes) == value
            }.getOrDefault(false)
        }
    }
}
