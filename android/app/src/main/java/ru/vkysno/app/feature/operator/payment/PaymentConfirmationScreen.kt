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
        Text("Оформление заказа", style = MaterialTheme.typography.headlineSmall)

        Text("Предварительная сумма: ${Money.formatRub(state.previewTotalKopecks)}")

        if (!state.orderCreated) {
            Text(
                "Сначала создайте заказ. Подтверждение оплаты — отдельный шаг после ответа сервера.",
                style = MaterialTheme.typography.bodyMedium,
            )
            if (state.unknownCreateResult) {
                Text(
                    "Предыдущий запрос создания мог выполниться на сервере. " +
                        "Повтор отправит тот же payload (тот же operation_id и client_created_at).",
                    color = MaterialTheme.colorScheme.error,
                )
            }
            Button(
                onClick = viewModel::createOrder,
                enabled = !state.isBusy,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    when {
                        state.isCreating -> "Создание…"
                        state.unknownCreateResult -> "Повторить создание заказа"
                        else -> "Создать заказ"
                    },
                )
            }
        } else {
            state.orderNumber?.let {
                Text("Заказ № $it создан", style = MaterialTheme.typography.titleMedium)
            }
            state.serverTotalKopecks?.let {
                Text(
                    "Сумма по серверу: ${Money.formatRub(it)}",
                    style = MaterialTheme.typography.titleMedium,
                )
            }
            if (state.totalsMismatch) {
                Text(
                    "Суммы отличаются: клиент ${Money.formatRub(state.previewTotalKopecks)}, " +
                        "сервер ${Money.formatRub(state.serverTotalKopecks ?: 0)}. " +
                        "Авторитетна сумма сервера. Подтвердите оплату отдельно.",
                    color = MaterialTheme.colorScheme.error,
                )
            }

            Text(
                "Подтверждение оплаты — отдельный запрос. Заказ ещё не считается оплаченным.",
                style = MaterialTheme.typography.bodyMedium,
            )

            OutlinedTextField(
                value = state.paymentMethod,
                onValueChange = viewModel::onPaymentMethodChange,
                modifier = Modifier.fillMaxWidth(),
                label = { Text("Способ оплаты (payment_method)") },
                singleLine = true,
                enabled = state.paymentFieldsEditable && !state.isBusy,
                supportingText = { Text("Например CASH_EXTERNAL или CARD_EXTERNAL") },
            )
            OutlinedTextField(
                value = state.paymentReference,
                onValueChange = viewModel::onPaymentReferenceChange,
                modifier = Modifier.fillMaxWidth(),
                label = { Text("Ссылка / референс (необязательно)") },
                singleLine = true,
                enabled = state.paymentFieldsEditable && !state.isBusy,
            )

            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(
                    checked = state.paymentConfirmedCheckbox,
                    onCheckedChange = viewModel::onConfirmedChange,
                    enabled = !state.isBusy,
                )
                Text("Подтверждаю, что заказ уже оплачен")
            }

            if (state.unknownPaymentResult) {
                Text(
                    "Предыдущий запрос оплаты мог выполниться на сервере. " +
                        "Повтор использует тот же operation_id, paid_at, method и reference.",
                    color = MaterialTheme.colorScheme.error,
                )
            }

            Button(
                onClick = viewModel::confirmPayment,
                enabled = state.canConfirmPayment,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    when {
                        state.isConfirmingPayment -> "Подтверждение…"
                        state.unknownPaymentResult -> "Повторить подтверждение оплаты"
                        else -> "Подтвердить оплату"
                    },
                )
            }
        }

        if (state.isBusy) CircularProgressIndicator()
        state.errorMessage?.let {
            Text(it, color = MaterialTheme.colorScheme.error)
        }
        TextButton(
            onClick = onBack,
            enabled = !state.isBusy,
        ) {
            Text("Назад к корзине")
        }
    }
}
