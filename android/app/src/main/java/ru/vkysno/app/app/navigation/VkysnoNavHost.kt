package ru.vkysno.app.app.navigation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import ru.vkysno.app.feature.device.DeviceStatusScreen
import ru.vkysno.app.feature.pairing.PairingScreen
import ru.vkysno.app.feature.settings.SettingsScreen
import ru.vkysno.app.feature.setup.ServerSetupScreen
import ru.vkysno.app.feature.setup.BootViewModel
import ru.vkysno.app.feature.setup.BootDestination

@Composable
fun VkysnoNavHost(
    navController: NavHostController,
    bootViewModel: BootViewModel = hiltViewModel(),
) {
    val bootState by bootViewModel.state.collectAsStateWithLifecycle()

    LaunchedEffect(bootState) {
        when (bootState) {
            BootDestination.Loading -> Unit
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
            // Empty while resolving local registration state.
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
