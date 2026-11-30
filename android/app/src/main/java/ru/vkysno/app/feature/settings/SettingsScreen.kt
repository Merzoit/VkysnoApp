package ru.vkysno.app.feature.settings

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
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
fun SettingsScreen(
    onBack: () -> Unit,
    onRegistrationCleared: () -> Unit,
    viewModel: SettingsViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()

    LaunchedEffect(state.registrationCleared) {
        if (state.registrationCleared) onRegistrationCleared()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = "Настройки подключения",
            style = MaterialTheme.typography.headlineSmall,
        )

        if (state.isPaired) {
            Text(
                text = "Устройство зарегистрировано. Смена адреса сервера запрещена, " +
                    "пока не сброшена регистрация (иначе Device Token мог бы уйти на другой хост).",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.8f),
            )
        }

        OutlinedTextField(
            value = state.addressInput,
            onValueChange = viewModel::onAddressChange,
            modifier = Modifier.fillMaxWidth(),
            label = { Text("Адрес сервера") },
            singleLine = true,
            enabled = !state.isPaired,
            readOnly = state.isPaired,
        )

        Button(
            onClick = {
                if (state.isPaired) viewModel.checkCurrentServer() else viewModel.saveAndCheck()
            },
            enabled = !state.isChecking,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                when {
                    state.isChecking -> "Проверка…"
                    state.isPaired -> "Проверить текущий сервер"
                    else -> "Сохранить и проверить"
                },
            )
        }

        if (state.isChecking) {
            CircularProgressIndicator()
        }

        state.message?.let { message ->
            Text(
                text = message,
                color = if (state.isError) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.primary
                },
            )
        }

        Text(
            text = "Сброс регистрации удалит локальный Device UUID, зашифрованный токен, " +
                "ключ Keystore и сведения об устройстве. Адрес сервера сохранится. " +
                "Потребуется новый pairing code.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
        )

        OutlinedButton(
            onClick = viewModel::clearRegistration,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("Сбросить регистрацию")
        }

        TextButton(onClick = onBack) {
            Text("Назад")
        }
    }
}
