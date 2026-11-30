package ru.vkysno.app.feature.device

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
fun DeviceStatusScreen(
    onOpenSettings: () -> Unit,
    onOpenOperator: () -> Unit,
    onOperatorDenied: () -> Unit,
    onOpenKitchen: () -> Unit,
    onKitchenDenied: () -> Unit,
    viewModel: DeviceStatusViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val device = state.device

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            text = "Устройство зарегистрировано",
            style = MaterialTheme.typography.headlineSmall,
        )

        if (device == null) {
            Text("Локальные данные устройства отсутствуют")
        } else {
            InfoRow("Название", device.name)
            InfoRow("Device ID", device.id)
            InfoRow("Тип", device.deviceType)
            InfoRow("Роль", device.role)
            if (!device.kitchenStationCode.isNullOrBlank()) {
                InfoRow("Кухонная станция", device.kitchenStationCode)
            }
        }

        InfoRow("Сервер", state.serverUrl ?: "—")
        InfoRow("Соединение", state.connectionLabel)
        InfoRow("Последняя проверка", state.lastCheckAt ?: "—")

        if (state.isRefreshing) {
            CircularProgressIndicator()
        }

        state.errorMessage?.let { message ->
            Text(
                text = message,
                color = MaterialTheme.colorScheme.error,
            )
        }

        Button(
            onClick = viewModel::refreshConnection,
            enabled = !state.isRefreshing,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("Проверить соединение")
        }

        Button(
            onClick = {
                if (state.canOpenOperator) onOpenOperator() else onOperatorDenied()
            },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("Операторский интерфейс")
        }

        if (!state.canOpenOperator) {
            Text(
                text = state.operatorDenialMessage,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
            )
        }

        Button(
            onClick = {
                if (state.canOpenKitchen) onOpenKitchen() else onKitchenDenied()
            },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("Кухонный интерфейс")
        }

        if (!state.canOpenKitchen) {
            Text(
                text = state.kitchenDenialMessage,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
            )
        }

        OutlinedButton(
            onClick = onOpenSettings,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("Настройки")
        }
    }
}

@Composable
private fun InfoRow(label: String, value: String) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyLarge,
        )
    }
}
