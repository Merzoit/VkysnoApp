package ru.vkysno.app.app.navigation

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import ru.vkysno.app.feature.device.DeviceStatusScreen
import ru.vkysno.app.feature.pairing.PairingScreen
import ru.vkysno.app.feature.settings.SettingsScreen
import ru.vkysno.app.feature.setup.BootDestination
import ru.vkysno.app.feature.setup.BootViewModel
import ru.vkysno.app.feature.setup.ServerSetupScreen

@Composable
fun VkysnoNavHost(
    navController: NavHostController,
    bootViewModel: BootViewModel = hiltViewModel(),
) {
    val bootState by bootViewModel.state.collectAsStateWithLifecycle()

    LaunchedEffect(bootState.destination) {
        when (bootState.destination) {
            BootDestination.Loading, BootDestination.Error -> Unit
            BootDestination.ServerSetup -> {
                navController.navigate(Routes.SERVER_SETUP) {
                    popUpTo(Routes.BOOT) { inclusive = true }
                }
            }
            BootDestination.Pairing -> {
                navController.navigate(Routes.PAIRING) {
                    popUpTo(Routes.BOOT) { inclusive = true }
                }
            }
            BootDestination.DeviceStatus -> {
                navController.navigate(Routes.DEVICE_STATUS) {
                    popUpTo(Routes.BOOT) { inclusive = true }
                }
            }
        }
    }

    NavHost(
        navController = navController,
        startDestination = Routes.BOOT,
    ) {
        composable(Routes.BOOT) {
            when (bootState.destination) {
                BootDestination.Loading -> {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center,
                    ) {
                        CircularProgressIndicator()
                    }
                }
                BootDestination.Error -> {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(24.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(
                            text = bootState.errorMessage
                                ?: "Не удалось проверить локальную регистрацию",
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodyLarge,
                        )
                        Button(onClick = bootViewModel::retryReconciliation) {
                            Text("Повторить")
                        }
                    }
                }
                else -> {
                    // Navigating away after reconciliation.
                }
            }
        }
        composable(Routes.SERVER_SETUP) {
            ServerSetupScreen(
                onConnected = {
                    navController.navigate(Routes.PAIRING) {
                        popUpTo(Routes.SERVER_SETUP) { inclusive = true }
                    }
                },
            )
        }
        composable(Routes.PAIRING) {
            PairingScreen(
                onPaired = {
                    navController.navigate(Routes.DEVICE_STATUS) {
                        popUpTo(Routes.PAIRING) { inclusive = true }
                    }
                },
                onOpenSettings = {
                    navController.navigate(Routes.SETTINGS)
                },
            )
        }
        composable(Routes.DEVICE_STATUS) {
            DeviceStatusScreen(
                onOpenSettings = {
                    navController.navigate(Routes.SETTINGS)
                },
            )
        }
        composable(Routes.SETTINGS) {
            SettingsScreen(
                onBack = { navController.popBackStack() },
                onRegistrationCleared = {
                    navController.navigate(Routes.SERVER_SETUP) {
                        popUpTo(0) { inclusive = true }
                    }
                },
            )
        }
    }
}
