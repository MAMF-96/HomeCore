package com.homecore.smarthome.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonColors
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.homecore.smarthome.ui.theme.HomeColors
import com.homecore.smarthome.ui.theme.LocalGlass
import com.homecore.smarthome.ui.theme.display

// ------------------------------------------------------------------------------------------------
// HomeCore design language: small reusable pieces mirroring the reference design's Tailwind recipes.
// ------------------------------------------------------------------------------------------------

/** Rounded-xl tile with a tinted fill and a coloured icon (`h-11 w-11 rounded-xl bg-[color]/15`). */
@Composable
fun IconTile(
    icon: ImageVector,
    color: Color,
    modifier: Modifier = Modifier,
    size: Dp = 44.dp,
    iconSize: Dp = 20.dp,
    active: Boolean = true,
    radius: Dp = 12.dp,
) {
    val bg = if (active) color.copy(alpha = 0.16f) else Color(0xFF94A3B8).copy(alpha = 0.14f)
    val fg = if (active) color else MaterialTheme.colorScheme.onSurfaceVariant
    Box(modifier.size(size).clip(RoundedCornerShape(radius)).background(bg), contentAlignment = Alignment.Center) {
        Icon(icon, null, tint = fg, modifier = Modifier.size(iconSize))
    }
}

/** Page title block: display-font heading + muted subtitle, actions aligned to the end. */
@Composable
fun PageHeader(title: String, subtitle: String? = null, modifier: Modifier = Modifier, actions: @Composable RowScope.() -> Unit = {}) {
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurface)
            if (subtitle != null) Text(
                subtitle, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically, content = actions)
    }
}

/** Small muted section caption ("Quick Scenes"). */
@Composable
fun SectionCaption(text: String, modifier: Modifier = Modifier) {
    Text(text, modifier, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

/** Card heading in the display face ("Appearance & Locale", "Automation Rules"). */
@Composable
fun CardTitle(text: String, modifier: Modifier = Modifier, icon: ImageVector? = null) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        if (icon != null) {
            Icon(icon, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
        }
        Text(text, style = MaterialTheme.typography.titleMedium, fontFamily = display, color = MaterialTheme.colorScheme.onSurface)
    }
}

@Composable
fun HairlineDivider(modifier: Modifier = Modifier) {
    Box(modifier.fillMaxWidth().height(1.dp).background(LocalGlass.current.divider))
}

/**
 * Segmented control: a `bg-white/6` well with rounded-lg segments; the selected one is raised (#1A2236) and cyan.
 * [trailing] can render a mono count next to the label.
 */
@Composable
fun <T> SegmentedTabs(
    items: List<T>,
    selected: T,
    onSelect: (T) -> Unit,
    label: (T) -> String,
    modifier: Modifier = Modifier,
    scrollable: Boolean = true,
    fill: Boolean = false,
    icon: ((T) -> ImageVector?)? = null,
    trailing: (@Composable (T, Boolean) -> Unit)? = null,
) {
    val glass = LocalGlass.current
    Row(
        modifier
            .then(if (scrollable && !fill) Modifier.horizontalScroll(rememberScrollState()) else Modifier)
            .clip(RoundedCornerShape(12.dp))
            .background(glass.well)
            .padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        items.forEach { item ->
            val sel = item == selected
            Row(
                (if (fill) Modifier.weight(1f) else Modifier)
                    .clip(RoundedCornerShape(8.dp))
                    .background(if (sel) glass.wellSelected else Color.Transparent)
                    .clickable { onSelect(item) }
                    .padding(horizontal = 12.dp, vertical = 7.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                icon?.invoke(item)?.let {
                    Icon(it, null, Modifier.size(14.dp), tint = if (sel) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Text(
                    label(item), style = MaterialTheme.typography.labelMedium, maxLines = 1,
                    color = if (sel) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                trailing?.invoke(item, sel)
            }
        }
    }
}

enum class PillStyle { Primary, Amber, Outline, Danger, Ghost, Light }

/** The reference's button recipes: rounded-xl, text-xs semibold, optional leading icon. */
@Composable
fun PillButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    style: PillStyle = PillStyle.Primary,
    enabled: Boolean = true,
    large: Boolean = false,
) {
    val glass = LocalGlass.current
    val cs = MaterialTheme.colorScheme
    val (bg, fg) = when (style) {
        PillStyle.Primary -> cs.primary to cs.onPrimary
        PillStyle.Amber -> Color(0xFFF59E0B) to HomeColors.Slate950
        PillStyle.Outline -> glass.well to cs.onSurface
        PillStyle.Danger -> HomeColors.Coral.copy(alpha = 0.15f) to HomeColors.Coral
        PillStyle.Ghost -> Color.Transparent to cs.onSurfaceVariant
        PillStyle.Light -> Color.White to HomeColors.Slate950
    }
    val shape = RoundedCornerShape(12.dp)
    Row(
        modifier
            .alpha(if (enabled) 1f else 0.45f)
            .clip(shape)
            .background(bg)
            .then(if (style == PillStyle.Outline) Modifier.border(1.dp, cs.outline, shape) else Modifier)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = if (large) 16.dp else 14.dp, vertical = if (large) 12.dp else 8.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) Icon(icon, null, tint = fg, modifier = Modifier.size(if (large) 16.dp else 14.dp))
        Text(
            text, color = fg, maxLines = 1, overflow = TextOverflow.Ellipsis,
            style = if (large) MaterialTheme.typography.labelLarge else MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

/** Small toggle chip ("Status LED", "Night IR"): border + 15% wash in [color] when on. */
@Composable
fun ToggleChip(text: String, on: Boolean, onClick: () -> Unit, color: Color = HomeColors.Cyan, enabled: Boolean = true, modifier: Modifier = Modifier) {
    val shape = RoundedCornerShape(8.dp)
    Text(
        text,
        modifier
            .alpha(if (enabled) 1f else 0.45f)
            .clip(shape)
            .background(if (on) color.copy(alpha = 0.15f) else Color.Transparent)
            .border(1.dp, if (on) color else MaterialTheme.colorScheme.outline, shape)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 5.dp),
        style = MaterialTheme.typography.labelSmall,
        color = if (on) color else MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/** Count badge rendered in mono next to a label. */
@Composable
fun CountText(count: Int, color: Color = HomeColors.Amber) {
    Text("$count", fontFamily = com.homecore.smarthome.ui.theme.mono, fontSize = 11.sp, fontWeight = FontWeight.Bold, color = color)
}

/**
 * The reference `control-slider`: 6dp rounded track (white/15 or a gradient [trackBrush]), active part in [accent],
 * and an 18dp off-white thumb ringed in [thumbRing].
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    valueRange: ClosedFloatingPointRange<Float> = 0f..1f,
    steps: Int = 0,
    onValueChangeFinished: (() -> Unit)? = null,
    accent: Color = MaterialTheme.colorScheme.primary,
    trackBrush: Brush? = null,
    thumbRing: Color = accent,
) {
    val interaction = remember { MutableInteractionSource() }
    val trackBase = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.15f)
    androidx.compose.material3.Slider(
        value = value, onValueChange = onValueChange, modifier = modifier, enabled = enabled,
        valueRange = valueRange, steps = steps, onValueChangeFinished = onValueChangeFinished,
        interactionSource = interaction,
        colors = SliderDefaults.colors(activeTickColor = Color.Transparent, inactiveTickColor = Color.Transparent),
        thumb = {
            Box(
                Modifier.size(18.dp).shadow(3.dp, CircleShape).clip(CircleShape).background(Color(0xFFF8FAFC))
                    .border(2.dp, if (enabled) thumbRing else MaterialTheme.colorScheme.outline, CircleShape)
            )
        },
        track = { state ->
            val span = (state.valueRange.endInclusive - state.valueRange.start).takeIf { it > 0f } ?: 1f
            val f = ((state.value - state.valueRange.start) / span).coerceIn(0f, 1f)
            Box(
                Modifier.fillMaxWidth().height(6.dp).clip(CircleShape)
                    .then(if (trackBrush != null) Modifier.background(trackBrush) else Modifier.background(trackBase))
                    .alpha(if (enabled) 1f else 0.4f)
            ) {
                if (trackBrush == null) Box(Modifier.fillMaxWidth(f).height(6.dp).clip(CircleShape).background(accent))
            }
        },
    )
}

/** Toggle in the reference look: cyan (or [color]) track, white thumb. */
@Composable
fun Switch(
    checked: Boolean,
    onCheckedChange: ((Boolean) -> Unit)?,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    color: Color = MaterialTheme.colorScheme.primary,
) {
    androidx.compose.material3.Switch(
        checked = checked, onCheckedChange = onCheckedChange, modifier = modifier, enabled = enabled,
        colors = SwitchDefaults.colors(
            checkedThumbColor = Color.White, checkedTrackColor = color, checkedBorderColor = Color.Transparent,
            uncheckedThumbColor = Color.White, uncheckedTrackColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.15f),
            uncheckedBorderColor = Color.Transparent,
        ),
        thumbContent = null,
    )
}

// ---- Material button wrappers with the reference's rounded-xl geometry (drop-in replacements). ----

private val ButtonShape = RoundedCornerShape(12.dp)
private val ButtonPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp)

@Composable
fun Button(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    colors: ButtonColors = ButtonDefaults.buttonColors(),
    contentPadding: PaddingValues = ButtonPadding,
    content: @Composable RowScope.() -> Unit,
) = androidx.compose.material3.Button(
    onClick = onClick, modifier = modifier, enabled = enabled, shape = ButtonShape, colors = colors,
    contentPadding = contentPadding, content = content,
)

@Composable
fun FilledTonalButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    colors: ButtonColors = ButtonDefaults.filledTonalButtonColors(
        containerColor = LocalGlass.current.well, contentColor = MaterialTheme.colorScheme.onSurface,
    ),
    contentPadding: PaddingValues = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
    content: @Composable RowScope.() -> Unit,
) = androidx.compose.material3.FilledTonalButton(
    onClick = onClick, modifier = modifier, enabled = enabled, shape = ButtonShape, colors = colors,
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline), contentPadding = contentPadding, content = content,
)

@Composable
fun OutlinedButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    colors: ButtonColors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.onSurface),
    contentPadding: PaddingValues = ButtonPadding,
    content: @Composable RowScope.() -> Unit,
) = androidx.compose.material3.OutlinedButton(
    onClick = onClick, modifier = modifier, enabled = enabled, shape = ButtonShape, colors = colors,
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline), contentPadding = contentPadding, content = content,
)

@Composable
fun TextButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    colors: ButtonColors = ButtonDefaults.textButtonColors(),
    contentPadding: PaddingValues = ButtonDefaults.TextButtonContentPadding,
    content: @Composable RowScope.() -> Unit,
) = androidx.compose.material3.TextButton(
    onClick = onClick, modifier = modifier, enabled = enabled, shape = RoundedCornerShape(10.dp), colors = colors,
    contentPadding = contentPadding, content = content,
)
