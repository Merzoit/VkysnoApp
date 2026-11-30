package ru.vkysno.app.data.remote.dto

import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import ru.vkysno.app.data.repository.toDomain
import ru.vkysno.app.domain.model.KitchenItemStatus

class KitchenDtoMappingTest {

    private val moshi = Moshi.Builder().addLast(KotlinJsonAdapterFactory()).build()
    private val adapter = moshi.adapter(KitchenItemDto::class.java)

    @Test
    fun parse_taskCentricSnakeCasePayload() {
        val json = """
            {
              "id": "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee",
              "task_id": "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee",
              "order_item_id": "11111111-2222-3333-4444-555555555555",
              "order_id": "99999999-8888-7777-6666-555555555555",
              "order_number": 42,
              "product_name": "Борщ",
              "quantity": 2,
              "comment": "без сметаны",
              "status": "PREPARING",
              "kitchen_station_code": "HOT",
              "created_at": "2026-11-30T12:00:00Z"
            }
        """.trimIndent()

        val dto = adapter.fromJson(json)!!

        assertEquals("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee", dto.id)
        assertEquals("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee", dto.taskId)
        assertEquals("11111111-2222-3333-4444-555555555555", dto.orderItemId)
        assertEquals("HOT", dto.kitchenStationCode)
        assertEquals("PREPARING", dto.status)
        assertEquals("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee", dto.resolvedTaskId())
        assertEquals("11111111-2222-3333-4444-555555555555", dto.resolvedOrderItemId())

        val domain = dto.toDomain()
        assertEquals("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee", domain!!.id)
        assertEquals("11111111-2222-3333-4444-555555555555", domain.orderItemId)
        assertEquals("HOT", domain.stationCode)
        assertEquals(KitchenItemStatus.PREPARING, domain.status)
    }

    @Test
    fun resolvedTaskId_prefersExplicitTaskId() {
        val dto = KitchenItemDto(
            id = "legacy-id",
            taskId = "task-pk",
            orderItemId = "oi-1",
            orderId = "ord",
            orderNumber = 1,
            productName = "X",
            quantity = 1,
            status = "NEW",
            kitchenStationCode = "COLD",
            createdAt = "t",
        )
        assertEquals("task-pk", dto.resolvedTaskId())
        assertEquals("task-pk", dto.toDomain()!!.id)
        assertEquals("COLD", dto.toDomain()!!.stationCode)
    }

    @Test
    fun unknownStatus_mapsToNullDomain() {
        val dto = KitchenItemDto(
            id = "t1",
            taskId = "t1",
            orderItemId = "oi",
            orderId = "ord",
            orderNumber = 1,
            productName = "X",
            quantity = 1,
            status = "NOT_A_STATUS",
            kitchenStationCode = "HOT",
            createdAt = "t",
        )
        assertNull(dto.toDomain())
    }

    @Test
    fun kitchenStationCode_fallsBackWhenBlank() {
        val dto = KitchenItemDto(
            id = "t1",
            orderId = "ord",
            orderNumber = 1,
            productName = "X",
            quantity = 1,
            status = "NEW",
            kitchenStationCode = "  ",
            createdAt = "t",
        )
        assertEquals("GRILL", dto.toDomain(fallbackStation = "GRILL")!!.stationCode)
    }
}