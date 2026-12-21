package app.videoslowmo.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val SlowMoColors = darkColorScheme(
    primary = Color(0xFFFF8A5C),
    onPrimary = Color(0xFF2A1106),
    primaryContainer = Color(0xFF4A2616),
    onPrimaryContainer = Color(0xFFFFDBCC),
    secondary = Color(0xFF6CC3FF),
    onSecondary = Color(0xFF00243A),
    background = Color(0xFF0F1115),
    onBackground = Color(0xFFE8EAF0),
    surface = Color(0xFF161A22),
    onSurface = Color(0xFFE8EAF0),
    surfaceVariant = Color(0xFF222733),
    onSurfaceVariant = Color(0xFFA2AABB),
    outline = Color(0xFF3A4152),
    outlineVariant = Color(0xFF2A303D),
    error = Color(0xFFFF6B6B),
)

@Composable
fun SlowMoTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = SlowMoColors, content = content)
}
