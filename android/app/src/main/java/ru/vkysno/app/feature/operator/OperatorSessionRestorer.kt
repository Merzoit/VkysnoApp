package ru.vkysno.app.feature.operator

import com.squareup.moshi.Moshi
import ru.vkysno.app.core.database.LocalOrderDao
import ru.vkysno.app.core.database.LocalOrderEntity
import ru.vkysno.app.core.database.LocalOrderSyncStatus
import ru.vkysno.app.core.database.OutboxDao
import ru.vkysno.app.core.database.OutboxOperationType
import ru.vkysno.app.core.database.OutboxStatus
import ru.vkysno.app.data.remote.dto.ConfirmPaymentRequestDto
import ru.vkysno.app.domain.model.CartLine
import ru.vkysno.app.domain.model.CartSnapshot
import ru.vkysno.app.domain.model.OrderSummary
import ru.vkysno.app.domain.model.PendingOrderOperation
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Rebuilds in-memory [OperatorSession] from durable LocalOrder + Outbox after process death.
 * Never mints new UUIDs for restored operations.
 */
@Singleton
class OperatorSessionRestorer @Inject constructor(
    private val localOrderDao: LocalOrderDao,
    private val outboxDao: OutboxDao,
    private val operatorSession: OperatorSession,
    moshi: Moshi,
) {
    private val paymentAdapter = moshi.adapter(ConfirmPaymentRequestDto::class.java)

    suspend fun hydrateIfNeeded() {
        if (operatorSession.pending.value != null) return
        val unfinished = localOrderDao.getUnfinishedOrders()
        val candidate = unfinished.firstOrNull() ?: return
        val restored = buildPending(candidate) ?: return
        operatorSession.restorePending(restored)
        if (restored.frozenCart.lines.isNotEmpty() && operatorSession.cart.value.isEmpty) {
            operatorSession.restoreCart(restored.frozenCart)
        }
    }

    private suspend fun buildPending(order: LocalOrderEntity): PendingOrderOperation {
        val items = localOrderDao.getItems(order.orderUuid)
        val frozen = CartSnapshot(
            lines = items.map { item ->
                CartLine(
                    productId = item.productId,
                    productName = item.productNameSnapshot,
                    unitPriceKopecks = item.unitPriceKopecks,
                    kitchenStationCode = item.kitchenStationCode,
                    menuVersion = item.menuVersion,
                    quantity = item.quantity,
                    itemId = item.itemUuid,
                )
            },
        )
        val createOp = outboxDao.getById(order.createOperationId)
        val paymentOps = outboxDao.getByEntityId(order.orderUuid)
            .filter { it.operationType == OutboxOperationType.ORDER_CONFIRM_PAYMENT }
            .sortedByDescending { it.createdAtEpochMs }
        val activePayment = paymentOps.firstOrNull { op ->
            op.status != OutboxStatus.FAILED_FINAL && op.status != OutboxStatus.CONFIRMED
        } ?: paymentOps.firstOrNull {
            it.status == OutboxStatus.CONFIRMED && order.paymentStatus != "PAID"
        }

        val createdOrder = when {
            order.syncStatus == LocalOrderSyncStatus.SYNCED && order.serverNumber != null ->
                OrderSummary(
                    id = order.orderUuid,
                    number = order.serverNumber,
                    paymentStatus = order.paymentStatus,
                    cookingStatus = "NEW",
                    subtotalKopecks = order.serverTotalKopecks ?: order.previewTotalKopecks,
                    discountTotalKopecks = 0,
                    totalKopecks = order.serverTotalKopecks ?: order.previewTotalKopecks,
                    paymentMethod = null,
                    comment = "",
                )
            else -> null
        }

        val paymentDto = activePayment?.let { paymentAdapter.fromJson(it.payload) }

        return PendingOrderOperation(
            orderId = order.orderUuid,
            createOperationId = order.createOperationId,
            clientCreatedAt = order.clientCreatedAt,
            frozenCart = frozen,
            previewTotalKopecks = order.previewTotalKopecks,
            createdOrder = createdOrder,
            awaitingSync = order.syncStatus == LocalOrderSyncStatus.PENDING_SYNC ||
                order.syncStatus == LocalOrderSyncStatus.DRAFT,
            createConflict = order.syncStatus == LocalOrderSyncStatus.CONFLICT,
            unknownCreateResult = createOp?.status == OutboxStatus.UNKNOWN_RESULT,
            createIdempotencyConflict = createOp?.status == OutboxStatus.CONFLICT &&
                (createOp.lastError?.contains("IDEMPOTENCY") == true),
            paymentOperationId = activePayment?.operationId,
            paidAt = paymentDto?.paidAt,
            paymentMethod = paymentDto?.paymentMethod,
            paymentReference = paymentDto?.paymentReference,
            unknownPaymentResult = activePayment?.status == OutboxStatus.UNKNOWN_RESULT,
            paymentIdempotencyConflict = activePayment?.status == OutboxStatus.CONFLICT,
            awaitingPaymentSync = activePayment?.status == OutboxStatus.PENDING ||
                activePayment?.status == OutboxStatus.RETRY_WAIT ||
                activePayment?.status == OutboxStatus.IN_PROGRESS,
        )
    }
}
