package ru.vkysno.app.domain.model

data class CartLine(
    val productId: String,
    val productName: String,
    val unitPriceKopecks: Long,
    val kitchenStationCode: String,
    val menuVersion: Int,
    val quantity: Int,
    /** Stable client item UUID for order create idempotency. */
    val itemId: String,
) {
    init {
        require(quantity > 0) { "quantity must be positive" }
    }

    val lineTotalKopecks: Long get() = unitPriceKopecks * quantity
}

data class CartSnapshot(
    val lines: List<CartLine> = emptyList(),
) {
    val totalKopecks: Long get() = lines.sumOf { it.lineTotalKopecks }
    val isEmpty: Boolean get() = lines.isEmpty()
    val menuVersion: Int get() = lines.maxOfOrNull { it.menuVersion } ?: 0
}
