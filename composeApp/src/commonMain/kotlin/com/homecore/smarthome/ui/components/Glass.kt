package com.homecore.smarthome.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.homecore.smarthome.ui.theme.HomeColors
import com.homecore.smarthome.ui.theme.LocalGlass

/** Frosted translucent panel: tinted fill + hairline gradient border + rounded corners. */
@Composable
fun GlassPanel(
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(24.dp),
    strong: Boolean = false,
    tint: Color? = null,
    contentPadding: Dp = 16.dp,
    /** Dialogs float over busy content: use a near-opaque frosted surface for legibility. */
    opaque: Boolean = false,
    content: @Composable BoxScope.() -> Unit,
) {
    val glass = LocalGlass.current
    val fill = if (opaque) androidx.compose.material3.MaterialTheme.colorScheme.surface.copy(alpha = 0.97f)
        else if (strong) glass.fillStrong else glass.fill
    Box(
        modifier
            .clip(shape)
            .background(if (tint != null) Brush.linearGradient(listOf(tint.copy(alpha = 0.22f), fill)) else Brush.linearGradient(listOf(fill, fill)))
            .border(1.dp, Brush.linearGradient(listOf(glass.border.copy(alpha = glass.border.alpha * 1.8f), glass.border)), shape)
            .padding(contentPadding),
        content = content,
    )
}

/** Gradient backdrop with soft blurred color blobs that the glass panels sit on. */
@Composable
fun AmbientBackground(content: @Composable BoxScope.() -> Unit) {
    val glass = LocalGlass.current
    Box(Modifier.fillMaxSize().background(glass.background)) {
        Box(Modifier.fillMaxSize().blur(90.dp)) {
            Box(
                Modifier.fillMaxSize().background(
                    Brush.radialGradient(listOf(HomeColors.Violet.copy(alpha = 0.22f), Color.Transparent), radius = 900f)
                )
            )
            Box(
                Modifier.fillMaxSize().background(
                    Brush.radialGradient(
                        listOf(HomeColors.Cyan.copy(alpha = 0.14f), Color.Transparent),
                        center = androidx.compose.ui.geometry.Offset(1400f, 1600f), radius = 1100f,
                    )
                )
            )
        }
        content()
    }
}
