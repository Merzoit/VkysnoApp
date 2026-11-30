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
                "Сначала создайте заказ. Он сохранится локально даже без сети. " +
                    "Подтверждение оплаты — отдельный шаг после синхронизации с сервером.",
                style = MaterialTheme.typography.bodyMedium,
            )
            when (state.createRecovery) {
                RecoveryUiKind.AwaitingSync -> Text(
                    "Заказ сохранён локально и ожидает отправки на сервер.",
                    color = MaterialTheme.colorScheme.tertiary,
                )
                RecoveryUiKind.UnknownOutcome -> Text(
                    "Результат неизвестен: предыдущий запрос мог выполниться на сервере. " +
                        "Доступен только повтор того же payload.",
                    color = MaterialTheme.colorScheme.error,
                )
                RecoveryUiKind.IdempotencyConflict -> Text(
                    "Конфликт идемпотентности. Операция сохранена. " +
                        "Не создавайте новую операцию — требуется разбирательство.",
                    color = MaterialTheme.colorScheme.error,
                )
                RecoveryUiKind.FinalFailure -> Text(
                    "Заказ не создан. Корзина разблокирована: обновите меню при необходимости " +
                        "и оформите заказ заново.",
                    color = MaterialTheme.colorScheme.error,
                )
                RecoveryUiKind.None -> Unit
            }
            Button(
                onClick = viewModel::createOrder,
                enabled = state.canCreateOrder,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    when {
                        state.isCreating -> "Создание…"
                        state.createRecovery == RecoveryUiKind.UnknownOutcome ->
                            "Повторить создание заказа"
                        state.createRecovery == RecoveryUiKind.FinalFailure ->
                            "Создать заказ заново"
                        else -> "Создать заказ"
                    },
                )
            }
        } else {
            if (state.awaitingSync || state.createRecovery == RecoveryUiKind.AwaitingSync) {
                Text(
                    "Ожидает синхронизации",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.tertiary,
                )
                state.orderUuid?.let {
                    Text("Локальный id: $it", style = MaterialTheme.typography.bodySmall)
                }
                Button(
                    onClick = viewModel::createOrder,
                    enabled = !state.isBusy,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(if (state.isCreating) "Синхронизация…" else "Повторить синхронизацию")
                }
            }
            if (state.createRecovery == RecoveryUiKind.UnknownOutcome) {
                Text(
                    "Результат создания неизвестен. Повтор использует тот же operation_id и payload.",
                    color = MaterialTheme.colorScheme.error,
                )
                Button(
                    onClick = viewModel::createOrder,
                    enabled = !state.isBusy,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(if (state.isCreating) "Повтор…" else "Повторить создание заказа")
                }
            }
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
                "Подтверждение оплаты — отдельный запрос через Outbox. " +
                    "Заказ ещё не считается оплаченным до ответа сервера.",
                style = MaterialTheme.typography.bodyMedium,
            )

            when (state.paymentRecovery) {
                RecoveryUiKind.AwaitingSync -> Text(
                    "Подтверждение оплаты сохранено локально и ожидает синхронизации.",
                    color = MaterialTheme.colorScheme.tertiary,
                )
                RecoveryUiKind.UnknownOutcome -> Text(
                    "Результат оплаты неизвестен. Повтор использует тот же operation_id, " +
                        "paid_at, method и reference.",
                    color = MaterialTheme.colorScheme.error,
                )
                RecoveryUiKind.IdempotencyConflict -> Text(
                    "Конфликт идемпотентности оплаты. Черновик оплаты сохранён. " +
                        "Не создавайте новую payment-операцию — требуется разбирательство.",
                    color = MaterialTheme.colorScheme.error,
                )
                RecoveryUiKind.FinalFailure -> Text(
                    "Оплата не подтверждена. Можно изменить способ оплаты и повторить " +
                        "(будет новый payment_operation_id).",
                    color = MaterialTheme.colorScheme.error,
                )
                RecoveryUiKind.None -> Unit
            }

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
                    enabled = !state.isBusy &&
                        state.paymentRecovery != RecoveryUiKind.IdempotencyConflict,
                )
                Text("Подтверждаю, что заказ уже оплачен")
            }

            Button(
                onClick = viewModel::confirmPayment,
                enabled = state.canConfirmPayment,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    when {
                        state.isConfirmingPayment -> "Подтверждение…"
                        state.paymentRecovery == RecoveryUiKind.AwaitingSync ->
                            "Повторить синхронизацию оплаты"
                        state.paymentRecovery == RecoveryUiKind.UnknownOutcome ->
                            "Повторить подтверждение оплаты"
                        state.paymentRecovery == RecoveryUiKind.FinalFailure ->
                            "Подтвердить оплату заново"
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
            enabled = !state.isBusy &&
                state.createRecovery != RecoveryUiKind.IdempotencyConflict &&
                state.paymentRecovery != RecoveryUiKind.IdempotencyConflict,
        ) {
            Text("Назад к корзине")
        }
    }
}
