package ru.vkysno.app.feature.setup

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
fun ServerSetupScreen(
    onConnected: () -> Unit,
    viewModel: ServerSetupViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()

    LaunchedEffect(state.connected) {
        if (state.connected) onConnected()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = "Vkysno",
            style = MaterialTheme.typography.headlineLarge,
            color = MaterialTheme.colorScheme.primary,
        )
        Text(
            text = "Подключение к локальному серверу",
            style = MaterialTheme.typography.titleMedium,
        )
        Text(
            text = "Укажите адрес backend в локальной сети, например http://192.168.1.10:8000. " +
                "HTTP допустим только в доверенной LAN.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f),
        )

        OutlinedTextField(
            value = state.addressInput,
            onValueChange = viewModel::onAddressChange,
            modifier = Modifier.fillMaxWidth(),
            label = { Text("Адрес сервера") },
            singleLine = true,
            isError = state.validationError != null,
            supportingText = {
                state.validationError?.let { Text(it) }
            },
        )

        Button(
            onClick = viewModel::checkConnection,
            enabled = !state.isChecking,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(if (state.isChecking) "Проверка…" else "Проверить соединение")
        }

        if (state.isChecking) {
            CircularProgressIndicator()
        }

        state.health?.let { health ->
            Text(
                text = buildString {
                    append("Статус: ${health.status}")
                    health.databaseOk?.let { append("\nPostgreSQL: ${if (it) "OK" else "FAIL"}") }
                    health.redisOk?.let { append("\nRedis: ${if (it) "OK" else "FAIL"}") }
                },
                style = MaterialTheme.typography.bodyMedium,
            )
            if (health.isHealthy) {
                Text(
                    text = "Соединение установлено",
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }

        state.errorMessage?.let { message ->
            Text(
                text = message,
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodyMedium,
            )
        }

        Spacer(modifier = Modifier.height(8.dp))
    }
}
