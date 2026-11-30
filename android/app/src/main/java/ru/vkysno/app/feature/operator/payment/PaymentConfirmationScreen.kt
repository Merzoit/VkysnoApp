package ru.vkysno.app.feature.operator.payment

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import ru.vkysno.app.domain.model.Money

@Composable
fun PaymentConfirmationScreen(
    onCompleted: () -> Unit,
    onBack: () -> Unit,
    viewModel: PaymentViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()

    LaunchedEffect(state.completedOrder) {
        if (state.completedOrder != null) onCompleted()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Подтверждение оплаты", style = MaterialTheme.typography.headlineSmall)
        Text("Предварительно: ${Money.formatRub(state.previewTotalKopecks)}")
        state.serverTotalKopecks?.let {
            Text(
                "Сумма по серверу: ${Money.formatRub(it)}",
                style = MaterialTheme.typography.titleMedium,
            )
        }
        state.orderNumber?.let {
            Text("Заказ № $it создан, ожидает подтверждения оплаты")
        }

        OutlinedTextField(
            value = state.paymentMethod,
            onValueChange = viewModel::onPaymentMethodChange,
            modifier = Modifier.fillMaxWidth(),
            label = { Text("Способ оплаты (payment_method)") },
            singleLine = true,
            supportingText = { Text("Например CASH_EXTERNAL или CARD_EXTERNAL") },
        )
        OutlinedTextField(
            value = state.paymentReference,
            onValueChange = viewModel::onPaymentReferenceChange,
            modifier = Modifier.fillMaxWidth(),
            label = { Text("Ссылка / референс (необязательно)") },
            singleLine = true,
        )

        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(
                checked = state.paymentConfirmedCheckbox,
                onCheckedChange = viewModel::onConfirmedChange,
            )
            Text("Подтверждаю, что заказ уже оплачен")
        }

        if (state.unknownResult) {
            Text(
                "Предыдущий запрос мог выполниться на сервере. Повтор использует тот же operation_id.",
                color = MaterialTheme.colorScheme.error,
            )
        }

        Button(
            onClick = viewModel::submit,
            enabled = !state.isSubmitting,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                when {
                    state.isSubmitting -> "Отправка…"
                    state.unknownResult -> "Повторить ту же операцию"
                    else -> "Создать заказ и подтвердить оплату"
                },
            )
        }
        if (state.isSubmitting) CircularProgressIndicator()
        state.errorMessage?.let {
            Text(it, color = MaterialTheme.colorScheme.error)
        }
        TextButton(onClick = onBack) { Text("Назад к корзине") }
    }
}
