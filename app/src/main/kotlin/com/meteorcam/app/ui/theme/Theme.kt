package com.meteorcam.app.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val Scheme = darkColorScheme(
    primary = Color(0xFFE4B15A),
    onPrimary = Color(0xFF1A1408),
    secondary = Color(0xFF9BB6D6),
    onSecondary = Color(0xFF102033),
    background = Color(0xFF07090D),
    onBackground = Color(0xFFE6E8EC),
    surface = Color(0xFF10151C),
    onSurface = Color(0xFFE6E8EC),
    surfaceVariant = Color(0xFF1A2230),
    onSurfaceVariant = Color(0xFFB7C0CE),
    error = Color(0xFFFFB4AB),
    onError = Color(0xFF690005),
)

@Composable
fun MeteorTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = Scheme,
        content = content,
    )
}
