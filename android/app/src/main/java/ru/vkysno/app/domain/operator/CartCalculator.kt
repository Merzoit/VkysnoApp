package ru.vkysno.app.domain.operator

import ru.vkysno.app.domain.model.CartLine
import ru.vkysno.app.domain.model.CartSnapshot
import ru.vkysno.app.domain.model.MenuProduct
import java.util.UUID

object CartCalculator {
    fun addProduct(cart: CartSnapshot, product: MenuProduct): CartSnapshot {
        require(product.isSellable) { "Product is not available" }
        val existing = cart.lines.firstOrNull { it.productId == product.id }
        val updated = if (existing != null) {
            cart.lines.map {
                if (it.productId == product.id) it.copy(quantity = it.quantity + 1) else it
            }
        } else {
            cart.lines + CartLine(
                productId = product.id,
                productName = product.name,
                unitPriceKopecks = product.priceKopecks,
                kitchenStationCode = product.kitchenStationCode,
                menuVersion = product.version,
                quantity = 1,
                itemId = UUID.randomUUID().toString(),
            )
        }
        return CartSnapshot(updated)
    }

    fun increase(cart: CartSnapshot, productId: String): CartSnapshot {
        return CartSnapshot(
            cart.lines.map {
                if (it.productId == productId) it.copy(quantity = it.quantity + 1) else it
            },
        )
    }

    fun decrease(cart: CartSnapshot, productId: String): CartSnapshot {
        val updated = cart.lines.mapNotNull { line ->
            if (line.productId != productId) return@mapNotNull line
            val next = line.quantity - 1
            if (next <= 0) null else line.copy(quantity = next)
        }
        return CartSnapshot(updated)
    }

    fun remove(cart: CartSnapshot, productId: String): CartSnapshot {
        return CartSnapshot(cart.lines.filterNot { it.productId == productId })
    }

    fun clear(): CartSnapshot = CartSnapshot()
}
