package ru.vkysno.app.feature.operator.result

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import ru.vkysno.app.domain.model.Money

@Composable
fun OrderResultScreen(
    onBackToMenu: () -> Unit,
    viewModel: OrderResultViewModel = hiltViewModel(),
) {
    val order by viewModel.order.collectAsStateWithLifecycle()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text("Заказ оформлен", style = MaterialTheme.typography.headlineSmall)
        if (order == null) {
            Text("Нет данных о заказе")
        } else {
            Text("Номер: ${order!!.number}")
            Text("Статус готовки: ${order!!.cookingStatus}")
            Text("Статус оплаты: ${order!!.paymentStatus}")
            Text("Сумма: ${Money.formatRub(order!!.totalKopecks)}")
            order!!.paymentMethod?.let { Text("Оплата: $it") }
        }
        Button(
            onClick = {
                viewModel.prepareNewOrder()
                onBackToMenu()
            },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("К меню")
        }
    }
}
