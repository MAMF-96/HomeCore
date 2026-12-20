package com.homecore.smarthome.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.homecore.smarthome.model.AcMode
import com.homecore.smarthome.model.DeviceType
import com.homecore.smarthome.model.SmartDevice
import com.homecore.smarthome.ui.camera.CameraThumbnail
import com.homecore.smarthome.ui.strings.LocalStrings
import com.homecore.smarthome.ui.strings.Strings
import com.homecore.smarthome.ui.theme.HomeColors
import com.homecore.smarthome.ui.theme.LocalGlass
import com.homecore.smarthome.ui.theme.Lucide
import com.homecore.smarthome.ui.theme.mono
import kotlin.math.roundToInt

/**
 * Device tile in the reference layout: type-coloured icon tile + square power button, name, "room · protocol",
 * hairline, then a mono primary reading with a muted secondary one. Drag sideways across a light to dim it.
 */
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
    /** Energy used today (plugs show it as their secondary reading). */
    energyKwh: Double? = null,
) {
    if (device.type == DeviceType.CAMERA) return CameraCard(device, arabic, selected, onClick, modifier)
    // Drag sideways across a light card to dim it, like sliding a finger along a real dimmer.
    val dimmable = onBrightness != null && device.brightness != null && device.isOnline
    var dragLevel by remember { mutableStateOf<Float?>(null) }
    var width by remember { mutableStateOf(1) }
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val latest by rememberUpdatedState(device)
    val commit by rememberUpdatedState(onBrightness)
    val s = LocalStrings.current
    val color = device.type.color()
    val sensor = device.type == DeviceType.SENSOR
    val lit = device.isOn && device.isOnline && device.isControllable

    GlassPanel(
        modifier = modifier.clip(RoundedCornerShape(16.dp))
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
            .clickable(onClick = onClick).heightIn(min = 180.dp),
        tint = if (lit) color else null,
        strong = selected,
        borderColor = if (selected) HomeColors.Cyan.copy(alpha = 0.65f) else null,
        contentPadding = 20.dp,
    ) {
        Column(Modifier.fillMaxWidth()) {
            Row(verticalAlignment = Alignment.Top) {
                IconTile(device.type.icon(), color, active = lit || sensor)
                Spacer(Modifier.weight(1f))
                if (device.isControllable) PowerSquare(lit, color, pending, enabled = device.isOnline && !pending, onToggle,
                    "${device.displayName(arabic)} ${if (device.isOn) s.off else s.on}")
            }
            Spacer(Modifier.height(20.dp))
            Text(
                device.displayName(arabic), style = MaterialTheme.typography.titleSmall,
                maxLines = 1, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurface,
            )
            Row(Modifier.padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    (device.areaName ?: if (arabic) device.room.labelAr else device.room.labelEn) + "  ·  " + device.protocol.label(),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false),
                )
                if (!device.isOnline) Text("  ·  ${s.offline}", style = MaterialTheme.typography.bodySmall, color = HomeColors.Coral, maxLines = 1)
            }
            Spacer(Modifier.height(20.dp))
            HairlineDivider()
            Row(Modifier.fillMaxWidth().padding(top = 12.dp), verticalAlignment = Alignment.Bottom) {
                Text(
                    dragLevel?.let { "${it.roundToInt()}%" } ?: device.primaryReading(s),
                    fontFamily = mono, fontSize = 18.sp, fontWeight = FontWeight.Medium,
                    color = if (dragLevel != null) color else MaterialTheme.colorScheme.onSurface, maxLines = 1,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    if (pending) "…" else device.secondaryReading(s, arabic, energyKwh),
                    style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1,
                )
            }
        }
    }
}

/** Square power button: filled with the device colour while on, outlined otherwise. */
@Composable
private fun PowerSquare(on: Boolean, color: Color, pending: Boolean, enabled: Boolean, onClick: () -> Unit, description: String) {
    val glass = LocalGlass.current
    val bg by animateColorAsState(if (on) color else glass.well)
    val shape = RoundedCornerShape(12.dp)
    Box(
        Modifier.size(40.dp).clip(shape).background(bg)
            .border(1.dp, if (on) Color.Transparent else MaterialTheme.colorScheme.outline, shape)
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        if (pending) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = if (on) HomeColors.OnCyan else color)
        else Icon(Lucide.Power, description, Modifier.size(16.dp), tint = if (on) HomeColors.OnCyan else MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

fun com.homecore.smarthome.model.Protocol.label(): String = when (this) {
    com.homecore.smarthome.model.Protocol.WIFI -> "Wi-Fi"
    com.homecore.smarthome.model.Protocol.MQTT -> "MQTT"
    com.homecore.smarthome.model.Protocol.LAN -> "LAN"
    com.homecore.smarthome.model.Protocol.MATTER -> "Matter"
}

private fun SmartDevice.primaryReading(s: Strings): String = when (type) {
    DeviceType.LIGHT -> if (isOn) "${brightness ?: 100}%" else s.off
    DeviceType.AC -> if (isOn) "${targetTempC ?: "-"}°C" else ambientTempC?.let { "${formatOne(it)}°C" } ?: s.off
    DeviceType.SWITCH -> "${if (isOn) (powerWatts ?: 0.0).roundToInt() else 0} W"
    DeviceType.SENSOR -> temperatureC?.let { "${formatOne(it)}°C" } ?: humidityPercent?.let { "$it%" } ?: "—"
    DeviceType.CAMERA -> streamKind?.name ?: "LIVE"
}

private fun SmartDevice.secondaryReading(s: Strings, arabic: Boolean, energyKwh: Double?): String = when (type) {
    DeviceType.LIGHT -> colorTempKelvin?.let { "${it}K" } ?: rgbHex ?: ""
    DeviceType.AC -> if (!isOn) s.off else when (acMode) {
        AcMode.HEAT -> if (arabic) "تدفئة" else "Heat"
        AcMode.FAN -> if (arabic) "مروحة" else "Fan"
        AcMode.AUTO -> if (arabic) "تلقائي" else "Auto"
        else -> if (arabic) "تبريد" else "Cool"
    }
    DeviceType.SWITCH -> energyKwh?.let { formatKwh(it) } ?: if (isOn) s.on else s.off
    DeviceType.SENSOR -> (if (temperatureC != null) humidityPercent?.let { "$it% RH" } else null)
        ?: batteryPercent?.let { "$it%" } ?: ""
    DeviceType.CAMERA -> if (isOnline) s.online else s.offline
}

/** Camera tile: full-bleed picture with a dark top gradient carrying name + mono stream kind and a LIVE badge. */
@Composable
private fun CameraCard(device: SmartDevice, arabic: Boolean, selected: Boolean, onClick: () -> Unit, modifier: Modifier) {
    val s = LocalStrings.current
    val shape = RoundedCornerShape(16.dp)
    Box(
        modifier.clip(shape).background(Color.Black)
            .border(1.dp, if (selected) HomeColors.Cyan.copy(alpha = 0.65f) else LocalGlass.current.border, shape)
            .clickable(onClick = onClick)
            .fillMaxWidth().aspectRatio(16f / 9f),
    ) {
        CameraThumbnail(device, Modifier.fillMaxWidth().aspectRatio(16f / 9f))
        Column(
            Modifier.fillMaxWidth().background(
                androidx.compose.ui.graphics.Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.75f), Color.Black.copy(alpha = 0.3f), Color.Transparent))
            ).padding(12.dp),
        ) {
            Text(device.displayName(arabic), color = Color.White, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                if (!device.isOnline) s.offline else listOfNotNull(device.streamKind?.name, device.areaName ?: if (arabic) device.room.labelAr else device.room.labelEn).joinToString(" · "),
                color = Color.White.copy(alpha = 0.8f), fontFamily = mono, fontSize = 10.sp, maxLines = 1,
            )
        }
        if (device.isOnline) LiveBadge(arabic, Modifier.align(Alignment.BottomStart).padding(10.dp))
    }
}

/** Coral pulsing dot + "LIVE". The infinite transition only exists while this is composed (online cameras). */
@Composable
fun LiveBadge(arabic: Boolean, modifier: Modifier = Modifier) {
    val pulse = rememberInfiniteTransition().animateFloat(
        initialValue = 0.35f, targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(900), RepeatMode.Reverse),
    )
    Row(
        modifier.clip(RoundedCornerShape(8.dp)).background(HomeColors.Coral.copy(alpha = 0.9f)).padding(horizontal = 8.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Read in the graphicsLayer lambda: the animation invalidates drawing only, never recomposition.
        Box(Modifier.size(6.dp).graphicsLayer { alpha = pulse.value }.clip(CircleShape).background(Color.White))
        Spacer(Modifier.width(5.dp))
        Text(if (arabic) "مباشر" else "LIVE", color = Color.White, fontFamily = mono, fontSize = 10.sp, fontWeight = FontWeight.Bold)
    }
}
