package ru.vkysno.app.core.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class OutboxPayloadHasherTest {

    @Test
    fun sha256_isStableForExactUtf8String() {
        val payload = """{"operation_id":"op-1","id":"ord-1"}"""
        val a = OutboxPayloadHasher.sha256Hex(payload)
        val b = OutboxPayloadHasher.sha256Hex(payload)
        assertEquals(a, b)
        assertEquals(64, a.length)
    }

    @Test
    fun sha256_changesWhenPayloadChanges() {
        val a = OutboxPayloadHasher.sha256Hex("""{"a":1}""")
        val b = OutboxPayloadHasher.sha256Hex("""{"a":2}""")
        assertNotEquals(a, b)
    }
}
