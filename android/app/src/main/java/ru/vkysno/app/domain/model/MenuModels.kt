package ru.vkysno.app.domain.model

data class MenuCategory(
    val id: String,
    val name: String,
    val sortOrder: Int,
    val products: List<MenuProduct>,
)

data class MenuProduct(
    val id: String,
    val categoryId: String,
    val name: String,
    val description: String,
    val priceKopecks: Long,
    val kitchenStationCode: String,
    val sortOrder: Int,
    val isActive: Boolean,
    val isAvailable: Boolean,
    val version: Int,
) {
    val isSellable: Boolean get() = isActive && isAvailable
}
