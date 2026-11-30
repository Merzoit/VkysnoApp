package ru.vkysno.app.feature.operator.cart

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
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
import ru.vkysno.app.domain.model.Money

@Composable
fun CartScreen(
    onContinue: () -> Unit,
    onBack: () -> Unit,
    viewModel: CartViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val cart = state.cart

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("Корзина", style = MaterialTheme.typography.headlineSmall)
            TextButton(onClick = onBack) { Text("К меню") }
        }

        state.lockMessage?.let {
            Text(it, color = MaterialTheme.colorScheme.error)
        }

        if (cart.isEmpty) {
            Text("Корзина пуста")
        } else {
            LazyColumn(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(cart.lines, key = { it.productId }) { line ->
                    Column(modifier = Modifier.fillMaxWidth()) {
                        Text(line.productName, style = MaterialTheme.typography.titleMedium)
                        Text(
                            "${Money.formatRub(line.unitPriceKopecks)} × ${line.quantity} = " +
                                Money.formatRub(line.lineTotalKopecks),
                        )
                        if (!state.cartLocked) {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(onClick = { viewModel.decrease(line.productId) }) {
                                    Text("−")
                                }
                                OutlinedButton(onClick = { viewModel.increase(line.productId) }) {
                                    Text("+")
                                }
                                TextButton(onClick = { viewModel.remove(line.productId) }) {
                                    Text("Удалить")
                                }
                            }
                        }
                    }
                }
            }
            Text(
                "Предварительная сумма: ${Money.formatRub(cart.totalKopecks)}",
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                "Итоговую сумму рассчитает сервер при создании заказа.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
            )
            Button(
                onClick = onContinue,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(if (state.cartLocked) "К оформлению" else "Оформить заказ")
            }
        }
    }
}
