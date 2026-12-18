package com.contextlens.translator.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val DarkColors = darkColorScheme(
    primary = Color(0xFF56B4E9),
    onPrimary = Color(0xFF062030),
    secondary = Color(0xFF7CCBF5),
    background = Color(0xFF0E1117),
    onBackground = Color(0xFFE8EEF5),
    surface = Color(0xFF161B22),
    onSurface = Color(0xFFE8EEF5),
    surfaceVariant = Color(0xFF1F2630),
    onSurfaceVariant = Color(0xFF9AA7B8),
    outline = Color(0xFF303946),
    error = Color(0xFFEF6C6C),
)

@Composable
fun ContextLensTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = DarkColors,
        content = content,
    )
}
