package com.homecore.smarthome.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.homecore.smarthome.model.DeviceType
import com.homecore.smarthome.model.SmartDevice
import com.homecore.smarthome.ui.camera.CameraThumbnail
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.width
import com.homecore.smarthome.ui.strings.LocalStrings

@Composable
fun DeviceCard(
    device: SmartDevice,
    arabic: Boolean,
    selected: Boolean,
    pending: Boolean,
    onClick: () -> Unit,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    onBrightness: ((Int) -> Unit)? = null,
) {
    if (device.type == DeviceType.CAMERA) return CameraCard(device, arabic, selected, onClick, modifier)
    // Drag sideways across a light card to dim it, like sliding a finger along a real dimmer.
    val dimmable = onBrightness != null && device.brightness != null && device.isOnline
    var dragLevel by remember { mutableStateOf<Float?>(null) }
    var width by remember { mutableStateOf(1) }
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val latest by androidx.compose.runtime.rememberUpdatedState(device)
    val commit by androidx.compose.runtime.rememberUpdatedState(onBrightness)
    val shownBrightness = dragLevel?.toInt() ?: device.brightness?.takeIf { device.isOn }
    val s = LocalStrings.current
    val accent = device.accent()
    val active = device.isOn || !device.isControllable
    val iconBg by animateColorAsState(if (active) accent.copy(alpha = 0.25f) else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f))
    val iconTint by animateColorAsState(if (active) accent else MaterialTheme.colorScheme.onSurfaceVariant)
    val scale by animateFloatAsState(if (selected) 1.02f else 1f)

    GlassPanel(
        modifier = modifier.scale(scale).clip(RoundedCornerShape(24.dp))
            .onSizeChanged { width = it.width.coerceAtLeast(1) }
            .then(
                if (dimmable) Modifier.pointerInput(device.id) {
                    detectHorizontalDragGestures(
                        onDragStart = { dragLevel = (if (latest.isOn) latest.brightness ?: 0 else 0).toFloat() },
                        onDragEnd = { dragLevel?.let { lvl -> commit?.invoke(lvl.toInt()) }; dragLevel = null },
                        onDragCancel = { dragLevel = null },
                    ) { change, dx ->
                        change.consume()
                        val delta = (if (rtl) -dx else dx) / width * 100f
                        dragLevel = ((dragLevel ?: 0f) + delta).coerceIn(0f, 100f)
                    }
                } else Modifier,
            )
            .clickable(onClick = onClick).heightIn(min = 148.dp),
        tint = if (device.isOn && device.isControllable) accent else null,
        strong = selected,
    ) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(42.dp).clip(CircleShape).background(iconBg), contentAlignment = Alignment.Center) {
                    Icon(device.type.icon(), null, tint = iconTint)
                }
                Spacer(Modifier.weight(1f))
                when {
                    pending -> CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp, color = accent)
                    device.isControllable -> Switch(checked = device.isOn, onCheckedChange = { onToggle() }, enabled = device.isOnline)
                    else -> Box(Modifier.size(8.dp).clip(CircleShape).background(if (device.isOnline) Color(0xFF5BE3A8) else Color.Gray))
                }
            }
            Text(
                device.displayName(arabic), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            Text(
                if (!device.isOnline) s.offline else device.statusLine(s),
                style = MaterialTheme.typography.bodySmall,
                color = if (active) accent else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
            if (dragLevel != null) Text(
                "${dragLevel!!.toInt()}%", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, color = accent,
            )
            shownBrightness?.let { b ->
                Box(Modifier.fillMaxWidth().height(4.dp).clip(CircleShape).background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))) {
                    Box(Modifier.fillMaxWidth(b / 100f).height(4.dp).clip(CircleShape).background(accent))
                }
            }
            Text(
                (device.areaName ?: if (arabic) device.room.labelAr else device.room.labelEn) + " · " + device.protocol.name,
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
    }
}

/** Camera tile: a live thumbnail (refreshing still) with a pulsing LIVE badge, name and room under it. */
@Composable
private fun CameraCard(device: SmartDevice, arabic: Boolean, selected: Boolean, onClick: () -> Unit, modifier: Modifier) {
    val s = LocalStrings.current
    val accent = device.accent()
    val scale by animateFloatAsState(if (selected) 1.02f else 1f)
    GlassPanel(
        modifier = modifier.scale(scale).clip(RoundedCornerShape(24.dp)).clickable(onClick = onClick).heightIn(min = 148.dp),
        tint = if (device.isOnline) accent else null,
        strong = selected,
        contentPadding = 10.dp,
    ) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(RoundedCornerShape(16.dp))) {
                CameraThumbnail(device, Modifier.fillMaxWidth().aspectRatio(16f / 9f))
                if (device.isOnline) LiveBadge(arabic, Modifier.align(Alignment.TopStart).padding(8.dp))
            }
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(horizontal = 4.dp)) {
                Icon(device.type.icon(), null, tint = accent, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Column(Modifier.weight(1f)) {
                    Text(device.displayName(arabic), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        if (!device.isOnline) s.offline else (device.areaName ?: if (arabic) device.room.labelAr else device.room.labelEn) + " · " + device.statusLine(s),
                        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1,
                    )
                }
            }
        }
    }
}

/** Red pulsing dot + "LIVE". The infinite transition only exists while this is composed (online cameras). */
@Composable
private fun LiveBadge(arabic: Boolean, modifier: Modifier = Modifier) {
    val pulse = rememberInfiniteTransition().animateFloat(
        initialValue = 0.35f, targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(900), RepeatMode.Reverse),
    )
    Row(
        modifier.clip(CircleShape).background(Color.Black.copy(alpha = 0.55f)).padding(horizontal = 8.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Read in the graphicsLayer lambda: the animation invalidates drawing only, never recomposition.
        Box(Modifier.size(7.dp).graphicsLayer { alpha = pulse.value }.clip(CircleShape).background(Color(0xFFFF4D4D)))
        Spacer(Modifier.width(5.dp))
        Text(if (arabic) "مباشر" else "LIVE", color = Color.White, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold)
    }
}
