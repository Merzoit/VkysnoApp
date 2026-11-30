package ru.vkysno.app.app.ui

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.navigation.compose.rememberNavController
import ru.vkysno.app.app.navigation.VkysnoNavHost

@Composable
fun VkysnoApp() {
    Surface(modifier = Modifier.fillMaxSize()) {
        val navController = rememberNavController()
        VkysnoNavHost(navController = navController)
    }
}
