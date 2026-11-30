package ru.vkysno.app.app.navigation

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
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
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import ru.vkysno.app.feature.device.DeviceStatusScreen
import ru.vkysno.app.feature.kitchen.board.KitchenBoardScreen
import ru.vkysno.app.feature.kitchen.login.KitchenLoginScreen
import ru.vkysno.app.feature.operator.cart.CartScreen
import ru.vkysno.app.feature.operator.login.OperatorLoginScreen
import ru.vkysno.app.feature.operator.menu.MenuScreen
import ru.vkysno.app.feature.operator.payment.PaymentConfirmationScreen
import ru.vkysno.app.feature.operator.result.OrderResultScreen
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
                else -> Unit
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
                onOpenOperator = {
                    navController.navigate(Routes.OPERATOR_LOGIN)
                },
                onOperatorDenied = {
                    navController.navigate(Routes.OPERATOR_DENIED)
                },
                onOpenKitchen = {
                    navController.navigate(Routes.KITCHEN_LOGIN)
                },
                onKitchenDenied = {
                    navController.navigate(Routes.KITCHEN_DENIED)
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
        composable(Routes.OPERATOR_DENIED) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    "Операторский интерфейс недоступен",
                    style = MaterialTheme.typography.headlineSmall,
                )
                Text(
                    "Кухонные устройства (HOT/COLD/GRILL) не могут создавать заказы. " +
                        "Нужно устройство с ролью OPERATOR, выданной сервером при pairing.",
                )
                TextButton(onClick = { navController.popBackStack() }) {
                    Text("Назад")
                }
            }
        }
        composable(Routes.OPERATOR_LOGIN) {
            OperatorLoginScreen(
                onLoggedIn = {
                    navController.navigate(Routes.OPERATOR_MENU) {
                        popUpTo(Routes.OPERATOR_LOGIN) { inclusive = true }
                    }
                },
                onBack = { navController.popBackStack() },
            )
        }
        composable(Routes.OPERATOR_MENU) {
            MenuScreen(
                onOpenCart = { navController.navigate(Routes.OPERATOR_CART) },
                onBack = {
                    navController.navigate(Routes.DEVICE_STATUS) {
                        popUpTo(Routes.DEVICE_STATUS) { inclusive = false }
                        launchSingleTop = true
                    }
                },
            )
        }
        composable(Routes.OPERATOR_CART) {
            CartScreen(
                onContinue = { navController.navigate(Routes.OPERATOR_PAYMENT) },
                onBack = { navController.popBackStack() },
            )
        }
        composable(Routes.OPERATOR_PAYMENT) {
            PaymentConfirmationScreen(
                onCompleted = {
                    navController.navigate(Routes.OPERATOR_RESULT) {
                        popUpTo(Routes.OPERATOR_MENU)
                    }
                },
                onBack = { navController.popBackStack() },
            )
        }
        composable(Routes.OPERATOR_RESULT) {
            OrderResultScreen(
                onBackToMenu = {
                    navController.navigate(Routes.OPERATOR_MENU) {
                        popUpTo(Routes.OPERATOR_MENU) { inclusive = true }
                    }
                },
            )
        }
        composable(Routes.KITCHEN_DENIED) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    "Кухонный интерфейс недоступен",
                    style = MaterialTheme.typography.headlineSmall,
                )
                Text(
                    "Нужно устройство с ролью KITCHEN и назначенной станцией HOT, COLD или GRILL. " +
                        "OPERATOR и ADMIN в кухонный интерфейс не допускаются.",
                )
                TextButton(onClick = { navController.popBackStack() }) {
                    Text("Назад")
                }
            }
        }
        composable(Routes.KITCHEN_LOGIN) {
            KitchenLoginScreen(
                onLoggedIn = {
                    navController.navigate(Routes.KITCHEN_BOARD) {
                        popUpTo(Routes.KITCHEN_LOGIN) { inclusive = true }
                    }
                },
                onBack = { navController.popBackStack() },
            )
        }
        composable(Routes.KITCHEN_BOARD) {
            KitchenBoardScreen(
                onBack = {
                    navController.navigate(Routes.DEVICE_STATUS) {
                        popUpTo(Routes.DEVICE_STATUS) { inclusive = false }
                        launchSingleTop = true
                    }
                },
            )
        }
    }
}
