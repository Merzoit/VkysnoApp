package ru.vkysno.app.feature.kitchen

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test
import ru.vkysno.app.domain.model.KitchenItemStatus

class KitchenPendingOpsTest {

    @Test
    fun `retry after unknown reuses operation id`() {
        val ops = KitchenPendingOps()
        val first = ops.beginOrReuse("item-1", KitchenItemStatus.PREPARING)
        ops.markUnknown("item-1")
        val second = ops.beginOrReuse("item-1", KitchenItemStatus.PREPARING)
        assertEquals(first.operationId, second.operationId)
        assertEquals(KitchenItemStatus.PREPARING, second.targetStatus)
    }

    @Test
    fun `clear allows new uuid`() {
        val ops = KitchenPendingOps()
        val first = ops.beginOrReuse("item-1", KitchenItemStatus.PREPARING)
        ops.clear("item-1")
        assertNull(ops.get("item-1"))
        val second = ops.beginOrReuse("item-1", KitchenItemStatus.PREPARING)
        assertNotEquals(first.operationId, second.operationId)
    }

    @Test
    fun `idempotency conflict keeps same operation`() {
        val ops = KitchenPendingOps()
        val first = ops.beginOrReuse("item-1", KitchenItemStatus.READY)
        ops.markIdempotencyConflict("item-1")
        val second = ops.beginOrReuse("item-1", KitchenItemStatus.READY)
        assertEquals(first.operationId, second.operationId)
        assertEquals(true, second.idempotencyConflict)
    }
}
