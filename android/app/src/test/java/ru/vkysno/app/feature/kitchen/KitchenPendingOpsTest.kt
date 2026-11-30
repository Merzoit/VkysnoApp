package ru.vkysno.app.feature.kitchen

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.vkysno.app.domain.model.KitchenItem
import ru.vkysno.app.domain.model.KitchenItemStatus

class KitchenPendingOpsTest {

    private fun item(id: String, status: KitchenItemStatus) = KitchenItem(
        id = id,
        orderItemId = "oi-$id",
        orderId = "o",
        orderNumber = 1,
        productName = "Soup",
        quantity = 1,
        comment = "",
        status = status,
        stationCode = "HOT",
        createdAt = "2026-11-30T12:00:00Z",
    )

    @Test
    fun `unknown result retry reuses same operation id`() {
        val ops = KitchenPendingOps()
        val created = ops.beginOrReuse("item-1", KitchenItemStatus.PREPARING, KitchenItemStatus.NEW)
        assertTrue(created is BeginStatusOpResult.Created)
        val opId = (created as BeginStatusOpResult.Created).op.operationId
        ops.markUnknown("item-1")

        val reused = ops.beginOrReuse("item-1", KitchenItemStatus.PREPARING, KitchenItemStatus.NEW)
        assertTrue(reused is BeginStatusOpResult.Reused)
        assertEquals(opId, (reused as BeginStatusOpResult.Reused).op.operationId)
        assertEquals(KitchenItemStatus.PREPARING, reused.op.targetStatus)
    }

    @Test
    fun `unknown result different target does not mint new uuid`() {
        val ops = KitchenPendingOps()
        val created = ops.beginOrReuse("item-1", KitchenItemStatus.PREPARING, KitchenItemStatus.NEW)
            as BeginStatusOpResult.Created
        ops.markUnknown("item-1")

        val blocked = ops.beginOrReuse("item-1", KitchenItemStatus.CANCELLED, KitchenItemStatus.NEW)
        assertTrue(blocked is BeginStatusOpResult.BlockedByPendingOperation)
        assertEquals(created.op.operationId, (blocked as BeginStatusOpResult.BlockedByPendingOperation).op.operationId)
        assertEquals(KitchenItemStatus.PREPARING, blocked.op.targetStatus)
        assertEquals(created.op.operationId, ops.get("item-1")!!.operationId)
    }

    @Test
    fun `idempotency conflict blocks all new operations`() {
        val ops = KitchenPendingOps()
        val created = ops.beginOrReuse("item-1", KitchenItemStatus.READY, KitchenItemStatus.PREPARING)
            as BeginStatusOpResult.Created
        ops.markIdempotencyConflict("item-1")

        val same = ops.beginOrReuse("item-1", KitchenItemStatus.READY, KitchenItemStatus.PREPARING)
        val other = ops.beginOrReuse("item-1", KitchenItemStatus.CANCELLED, KitchenItemStatus.PREPARING)
        assertTrue(same is BeginStatusOpResult.BlockedByIdempotencyConflict)
        assertTrue(other is BeginStatusOpResult.BlockedByIdempotencyConflict)
        assertEquals(created.op.operationId, ops.get("item-1")!!.operationId)
    }

    @Test
    fun `snapshot confirming target clears pending`() {
        val ops = KitchenPendingOps()
        ops.beginOrReuse("item-1", KitchenItemStatus.PREPARING, KitchenItemStatus.NEW)
        ops.markUnknown("item-1")
        val result = ops.reconcileWithItems(listOf(item("item-1", KitchenItemStatus.PREPARING)))
        assertEquals(listOf("item-1"), result.clearedItemIds)
        assertNull(ops.get("item-1"))
    }

    @Test
    fun `snapshot at baseline keeps pending for retry`() {
        val ops = KitchenPendingOps()
        val created = ops.beginOrReuse("item-1", KitchenItemStatus.PREPARING, KitchenItemStatus.NEW)
            as BeginStatusOpResult.Created
        ops.markUnknown("item-1")
        val result = ops.reconcileWithItems(listOf(item("item-1", KitchenItemStatus.NEW)))
        assertTrue(result.clearedItemIds.isEmpty())
        assertTrue(result.ambiguousItemIds.isEmpty())
        assertEquals(created.op.operationId, ops.get("item-1")!!.operationId)
    }

    @Test
    fun `ambiguous snapshot keeps pending and reports`() {
        val ops = KitchenPendingOps()
        ops.beginOrReuse("item-1", KitchenItemStatus.PREPARING, KitchenItemStatus.NEW)
        ops.markUnknown("item-1")
        val result = ops.reconcileWithItems(listOf(item("item-1", KitchenItemStatus.CANCELLED)))
        assertEquals(listOf("item-1"), result.ambiguousItemIds)
        assertTrue(ops.get("item-1")!!.unknownResult)
    }

    @Test
    fun `clear after final failure allows new uuid`() {
        val ops = KitchenPendingOps()
        val first = ops.beginOrReuse("item-1", KitchenItemStatus.PREPARING, KitchenItemStatus.NEW)
            as BeginStatusOpResult.Created
        ops.clear("item-1")
        val second = ops.beginOrReuse("item-1", KitchenItemStatus.CANCELLED, KitchenItemStatus.NEW)
            as BeginStatusOpResult.Created
        assertNotEquals(first.op.operationId, second.op.operationId)
    }

    @Test
    fun `in-flight different target is blocked without replacing`() {
        val ops = KitchenPendingOps()
        val first = ops.beginOrReuse("item-1", KitchenItemStatus.PREPARING, KitchenItemStatus.NEW)
            as BeginStatusOpResult.Created
        val blocked = ops.beginOrReuse("item-1", KitchenItemStatus.CANCELLED, KitchenItemStatus.NEW)
        assertTrue(blocked is BeginStatusOpResult.BlockedByPendingOperation)
        assertEquals(first.op.operationId, ops.get("item-1")!!.operationId)
        assertEquals(KitchenItemStatus.PREPARING, ops.get("item-1")!!.targetStatus)
    }

    @Test
    fun `in-flight op is not cleared by snapshot that already shows target`() {
        val ops = KitchenPendingOps()
        val created = ops.beginOrReuse("item-1", KitchenItemStatus.PREPARING, KitchenItemStatus.NEW)
            as BeginStatusOpResult.Created
        assertFalse(created.op.unknownResult)

        val result = ops.reconcileWithItems(listOf(item("item-1", KitchenItemStatus.PREPARING)))
        assertTrue(result.clearedItemIds.isEmpty())
        assertTrue(result.ambiguousItemIds.isEmpty())
        assertEquals(created.op.operationId, ops.get("item-1")!!.operationId)
        assertFalse(ops.get("item-1")!!.unknownResult)
    }
}
