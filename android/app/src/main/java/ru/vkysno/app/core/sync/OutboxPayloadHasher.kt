package ru.vkysno.app.core.sync

import java.security.MessageDigest

/**
 * Single payload hash algorithm for enqueue and SyncEngine verification.
 * SHA-256 of the exact UTF-8 serialized REST body string (no re-canonicalization).
 */
object OutboxPayloadHasher {
    fun sha256Hex(payloadUtf8: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val hash = digest.digest(payloadUtf8.toByteArray(Charsets.UTF_8))
        return buildString(hash.size * 2) {
            for (b in hash) {
                append("%02x".format(b))
            }
        }
    }
}
