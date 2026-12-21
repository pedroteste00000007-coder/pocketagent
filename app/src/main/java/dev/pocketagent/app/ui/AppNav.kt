package dev.pocketagent.app.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import dev.pocketagent.app.ui.chat.ChatScreen
import dev.pocketagent.app.ui.sessions.SessionsScreen
import dev.pocketagent.app.ui.settings.SettingsScreen

private const val SETTINGS = "settings"
private const val SESSIONS = "sessions"

@Composable
fun AppNav() {
    val container = rememberAppContainer()
    val navController = rememberNavController()
    var startDestination by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        startDestination = if (container.settings.current().isConfigured) SESSIONS else SETTINGS
    }

    val start = startDestination
    if (start == null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator()
        }
        return
    }

    NavHost(navController = navController, startDestination = start) {
        composable(SETTINGS) {
            val hasPrevious = navController.previousBackStackEntry != null
            SettingsScreen(
                showBack = hasPrevious,
                onBack = { navController.popBackStack() },
                onSaved = {
                    if (navController.previousBackStackEntry != null) {
                        // Opened from sessions: go back to the list instead of
                        // stacking a second copy of it.
                        navController.popBackStack()
                    } else {
                        navController.navigate(SESSIONS) {
                            popUpTo(SETTINGS) { inclusive = true }
                            launchSingleTop = true
                        }
                    }
                },
            )
        }
        composable(SESSIONS) {
            SessionsScreen(
                onOpenSession = { id -> navController.navigate("chat/$id") },
                onOpenSettings = {
                    navController.navigate(SETTINGS) { launchSingleTop = true }
                },
            )
        }
        composable(
            route = "chat/{sessionId}",
            arguments = listOf(navArgument("sessionId") { type = NavType.StringType }),
        ) { entry ->
            ChatScreen(
                sessionId = entry.arguments?.getString("sessionId").orEmpty(),
                onBack = { navController.popBackStack() },
            )
        }
    }
}
