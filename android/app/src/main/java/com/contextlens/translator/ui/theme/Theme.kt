package com.contextlens.translator.ui.theme

import android.app.Activity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat

/** Warm Washi Paper & Botanical Sage — Light editorial palette matching the floating ceramic orb. */
private val EditorialLightColors = lightColorScheme(
    primary = Color(0xFF3A6351),           // Botanical Sage Moss
    onPrimary = Color(0xFFFAF7F2),
    primaryContainer = Color(0xFFDCE8E1),
    onPrimaryContainer = Color(0xFF1E3A2E),
    secondary = Color(0xFF384A69),         // Aizome Indigo
    onSecondary = Color(0xFFFAF7F2),
    background = Color(0xFFF6F1E7),        // Warm Washi Ivory
    onBackground = Color(0xFF23201C),      // Sumi Charcoal
    surface = Color(0xFFFAF7F2),           // Fine Paper Card
    onSurface = Color(0xFF23201C),
    surfaceVariant = Color(0xFFEFE9DD),    // Warm Linen
    onSurfaceVariant = Color(0xFF6E665B),  // Warm Stone
    outline = Color(0xFFD8CEBE),
    error = Color(0xFFB8422C),             // Vermilion Seal
    onError = Color(0xFFFAF7F2),
)

/** Matte Sumi Charcoal & Soft Celadon — Dark editorial palette for low-light reading. */
private val EditorialDarkColors = darkColorScheme(
    primary = Color(0xFF78A891),           // Soft Celadon Sage
    onPrimary = Color(0xFF11221B),
    primaryContainer = Color(0xFF243C32),
    onPrimaryContainer = Color(0xFFD6EAE0),
    secondary = Color(0xFF8CA2C4),         // Soft Aizome Indigo
    onSecondary = Color(0xFF131D2D),
    background = Color(0xFF161412),        // Warm Obsidian Sumi
    onBackground = Color(0xFFEFEAE0),      // Warm Ivory Ink
    surface = Color(0xFF1E1B18),           // Matte Charcoal Paper
    onSurface = Color(0xFFEFEAE0),
    surfaceVariant = Color(0xFF282420),
    onSurfaceVariant = Color(0xFFA89F92),  // Warm Ash
    outline = Color(0xFF3A342E),
    error = Color(0xFFDF6B55),             // Soft Vermilion
    onError = Color(0xFF2B110C),
)

@Composable
fun ContextLensTheme(
    themeMode: String = "system",
    content: @Composable () -> Unit,
) {
    val systemDark = isSystemInDarkTheme()
    val useDark = when (themeMode.lowercase()) {
        "light" -> false
        "dark" -> true
        else -> systemDark
    }
    val colors = if (useDark) EditorialDarkColors else EditorialLightColors

    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as? Activity)?.window ?: return@SideEffect
            @Suppress("DEPRECATION")
            window.statusBarColor = colors.background.toArgb()
            @Suppress("DEPRECATION")
            window.navigationBarColor = colors.surface.toArgb()
            val controller = WindowCompat.getInsetsController(window, view)
            controller.isAppearanceLightStatusBars = !useDark
            controller.isAppearanceLightNavigationBars = !useDark
        }
    }

    MaterialTheme(
        colorScheme = colors,
        content = content,
    )
}
