package com.homecore.smarthome.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color

object HomeColors {
    val Cyan = Color(0xFF4FD8EB)
    val Violet = Color(0xFF8B7CF6)
    val Amber = Color(0xFFFFB74D)
    val Mint = Color(0xFF5BE3A8)
    val Coral = Color(0xFFFF6B6B)
    val Ice = Color(0xFF7CC7FF)
}

private val Dark = darkColorScheme(
    primary = HomeColors.Cyan,
    onPrimary = Color(0xFF00222A),
    secondary = HomeColors.Violet,
    tertiary = HomeColors.Amber,
    background = Color(0xFF070B14),
    surface = Color(0xFF0E1422),
    surfaceVariant = Color(0xFF1A2236),
    onSurface = Color(0xFFE8ECF6),
    onSurfaceVariant = Color(0xFF9AA6C2),
    outline = Color(0x33FFFFFF),
    error = HomeColors.Coral,
)

private val Light = lightColorScheme(
    primary = Color(0xFF006A7A),
    secondary = Color(0xFF5B4CC4),
    tertiary = Color(0xFFB26A00),
    background = Color(0xFFEEF2F9),
    surface = Color(0xFFFFFFFF),
    surfaceVariant = Color(0xFFE1E7F2),
    onSurface = Color(0xFF111827),
    onSurfaceVariant = Color(0xFF4B5568),
    outline = Color(0x22000000),
    error = Color(0xFFD32F2F),
)

@Immutable
data class GlassStyle(
    val fill: Color,
    val fillStrong: Color,
    val border: Color,
    val background: Brush,
)

val LocalGlass = staticCompositionLocalOf {
    GlassStyle(Color.Transparent, Color.Transparent, Color.Transparent, Brush.verticalGradient(listOf(Color.Black, Color.Black)))
}

fun glassStyle(dark: Boolean) = if (dark) GlassStyle(
    fill = Color.White.copy(alpha = 0.06f),
    fillStrong = Color.White.copy(alpha = 0.10f),
    border = Color.White.copy(alpha = 0.12f),
    background = Brush.linearGradient(listOf(Color(0xFF0B1226), Color(0xFF070B14), Color(0xFF151034))),
) else GlassStyle(
    fill = Color.White.copy(alpha = 0.65f),
    fillStrong = Color.White.copy(alpha = 0.85f),
    border = Color.Black.copy(alpha = 0.06f),
    background = Brush.linearGradient(listOf(Color(0xFFE6F3FF), Color(0xFFF4F1FF), Color(0xFFEFF7F4))),
)

@Composable
fun HomeCoreTheme(dark: Boolean, content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = if (dark) Dark else Light, typography = Typography(), content = content)
}
