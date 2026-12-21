package dev.pocketagent.app.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val DarkColors = darkColorScheme(
    primary = Color(0xFF3DDC97),
    onPrimary = Color(0xFF002114),
    primaryContainer = Color(0xFF0E3B2B),
    onPrimaryContainer = Color(0xFFB9F5D8),
    secondary = Color(0xFF8AB4F8),
    onSecondary = Color(0xFF0A2540),
    secondaryContainer = Color(0xFF16324F),
    onSecondaryContainer = Color(0xFFD6E4FF),
    tertiary = Color(0xFFF2C66D),
    background = Color(0xFF0B0F14),
    onBackground = Color(0xFFE6EDF3),
    surface = Color(0xFF0F141A),
    onSurface = Color(0xFFE6EDF3),
    surfaceVariant = Color(0xFF1A222C),
    onSurfaceVariant = Color(0xFFA9B7C6),
    outline = Color(0xFF2E3A47),
    outlineVariant = Color(0xFF222C36),
    error = Color(0xFFFF7B72),
    onError = Color(0xFF3A0906),
    errorContainer = Color(0xFF4A1411),
    onErrorContainer = Color(0xFFFFDAD6),
)

private val LightColors = lightColorScheme(
    primary = Color(0xFF0B7A55),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFB9F5D8),
    onPrimaryContainer = Color(0xFF002114),
    secondary = Color(0xFF2A5B9E),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFD6E4FF),
    onSecondaryContainer = Color(0xFF0A2540),
    tertiary = Color(0xFF7A5900),
    background = Color(0xFFF7F9FB),
    onBackground = Color(0xFF101820),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF101820),
    surfaceVariant = Color(0xFFE7EDF3),
    onSurfaceVariant = Color(0xFF46525F),
    outline = Color(0xFFB8C4D0),
    outlineVariant = Color(0xFFDCE4EC),
    error = Color(0xFFBA1A1A),
    onError = Color.White,
    errorContainer = Color(0xFFFFDAD6),
    onErrorContainer = Color(0xFF410002),
)

@Composable
fun PocketAgentTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = if (darkTheme) DarkColors else LightColors,
        content = content,
    )
}
