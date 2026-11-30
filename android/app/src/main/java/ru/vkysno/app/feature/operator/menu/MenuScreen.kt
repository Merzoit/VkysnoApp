package ru.vkysno.app.feature.operator.menu

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import ru.vkysno.app.domain.model.MenuProduct
import ru.vkysno.app.domain.model.Money

@Composable
fun MenuScreen(
    onOpenCart: () -> Unit,
    onBack: () -> Unit,
    viewModel: MenuViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("Меню", style = MaterialTheme.typography.headlineSmall)
            TextButton(onClick = onBack) { Text("Назад") }
        }

        when {
            state.isLoading -> {
                CircularProgressIndicator(modifier = Modifier.padding(24.dp))
            }
            state.errorMessage != null -> {
                Text(state.errorMessage!!, color = MaterialTheme.colorScheme.error)
                Button(onClick = viewModel::refresh) { Text("Повторить") }
            }
            state.categories.isEmpty() || state.categories.all { it.products.isEmpty() } -> {
                Text("Меню пусто")
                Button(onClick = viewModel::refresh) { Text("Обновить") }
            }
            else -> {
                LazyColumn(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    state.categories.forEach { category ->
                        if (category.products.isEmpty()) return@forEach
                        item(key = "cat-${category.id}") {
                            Text(
                                text = category.name,
                                style = MaterialTheme.typography.titleMedium,
                                modifier = Modifier.padding(top = 12.dp, bottom = 4.dp),
                            )
                            HorizontalDivider()
                        }
                        items(category.products, key = { it.id }) { product ->
                            ProductRow(product = product, onAdd = { viewModel.addToCart(product) })
                        }
                    }
                }
            }
        }

        OutlinedButton(
            onClick = onOpenCart,
            enabled = state.cartCount > 0,
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 8.dp),
        ) {
            Text(
                "Корзина · ${state.cartCount} · ${Money.formatRub(state.cartTotalKopecks)}",
            )
        }
    }
}

@Composable
private fun ProductRow(product: MenuProduct, onAdd: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(product.name, style = MaterialTheme.typography.bodyLarge)
            Text(
                Money.formatRub(product.priceKopecks),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
            )
            Text(
                if (product.isSellable) "Доступно" else "Недоступно",
                style = MaterialTheme.typography.labelMedium,
            )
        }
        Button(onClick = onAdd, enabled = product.isSellable) {
            Text("В корзину")
        }
    }
}
