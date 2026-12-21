package dev.pocketagent.app.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import dev.pocketagent.app.PocketAgentApp
import dev.pocketagent.app.core.AppContainer

@Composable
fun rememberAppContainer(): AppContainer {
    val context = LocalContext.current.applicationContext as PocketAgentApp
    return remember(context) { context.container }
}
