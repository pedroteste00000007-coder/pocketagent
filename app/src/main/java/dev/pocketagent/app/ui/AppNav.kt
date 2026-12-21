package dev.pocketagent.app.ui

import androidx.compose.runtime.Composable
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import dev.pocketagent.app.ui.chat.ChatScreen
import dev.pocketagent.app.ui.connect.ConnectScreen
import dev.pocketagent.app.ui.sessions.SessionsScreen

@Composable
fun AppNav() {
    val navController = rememberNavController()
    NavHost(navController = navController, startDestination = "connect") {
        composable("connect") {
            ConnectScreen(
                onConnected = {
                    navController.navigate("sessions") {
                        popUpTo("connect") { inclusive = true }
                        launchSingleTop = true
                    }
                },
            )
        }
        composable("sessions") {
            SessionsScreen(
                onOpenSession = { id -> navController.navigate("chat/$id") },
                onOpenSettings = { navController.navigate("connect") },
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
