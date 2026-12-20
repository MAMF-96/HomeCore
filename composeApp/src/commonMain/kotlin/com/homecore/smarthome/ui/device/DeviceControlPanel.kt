package com.homecore.smarthome.ui.device

import com.homecore.smarthome.model.RoomId
import com.homecore.smarthome.model.CameraStreamKind
import com.homecore.smarthome.integration.camera.redactCredentials
import com.homecore.smarthome.ui.camera.CameraView
import com.homecore.smarthome.ui.camera.CameraFeedView
import com.homecore.smarthome.ui.camera.CameraRecorder
import com.homecore.smarthome.ui.camera.CaptureNotice
import com.homecore.smarthome.ui.camera.CaptureNoticeBar
import com.homecore.smarthome.ui.camera.RecordingBadge
import com.homecore.smarthome.ui.camera.HoldToTalkButton
import com.homecore.smarthome.ui.camera.issueText
import com.homecore.smarthome.ui.camera.V720Controls
import com.homecore.smarthome.ui.camera.micCaptureSupported
import com.homecore.smarthome.ui.camera.rememberTalkController
import com.homecore.smarthome.ui.camera.captureScope
import com.homecore.smarthome.ui.camera.rememberCameraFeed
import com.homecore.smarthome.ui.camera.rememberElapsed
import com.homecore.smarthome.ui.camera.savePhoto
import com.homecore.smarthome.ui.camera.toNotice
import com.homecore.smarthome.media.MediaSaver
import com.homecore.smarthome.integration.camera.v720.V720SdState
import com.homecore.smarthome.integration.camera.v720.V720Streams
import com.homecore.smarthome.integration.camera.pv.PvCamera
import com.homecore.smarthome.integration.camera.pv.PvCameras
import com.homecore.smarthome.integration.camera.pv.PvState
import com.homecore.smarthome.ui.camera.PvSdCardDialog
import com.homecore.smarthome.ui.camera.formatBytesShort
import com.homecore.smarthome.ui.camera.pvBatteryLabel
import androidx.compose.material.icons.rounded.PhotoCamera
import androidx.compose.material.icons.rounded.FiberManualRecord
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.SdCard
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import com.homecore.smarthome.ui.camera.nativeVideoSupported
import com.homecore.smarthome.ui.camera.pcmPlaybackSupported
import com.homecore.smarthome.model.CameraAction
import com.homecore.smarthome.model.DeviceCommand
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Fullscreen
import androidx.compose.material.icons.rounded.FullscreenExit
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MicOff
import com.homecore.smarthome.ui.components.FilledTonalButton
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.homecore.smarthome.model.AC_MAX_TEMP
import com.homecore.smarthome.model.AC_MIN_TEMP
import com.homecore.smarthome.model.AcMode
import com.homecore.smarthome.model.DeviceType
import com.homecore.smarthome.model.SmartDevice
import com.homecore.smarthome.presentation.SmartHomeViewModel
import com.homecore.smarthome.ui.components.GlassPanel
import com.homecore.smarthome.ui.components.HistoryChart
import com.homecore.smarthome.ui.components.LogbookList
import com.homecore.smarthome.ui.components.accent
import com.homecore.smarthome.ui.components.formatOne
import com.homecore.smarthome.ui.components.icon
import com.homecore.smarthome.ui.components.kelvinColor
import com.homecore.smarthome.ui.components.parseHex
import com.homecore.smarthome.ui.components.toHex
import com.homecore.smarthome.ui.strings.LocalStrings
import com.homecore.smarthome.ui.components.HairlineDivider
import com.homecore.smarthome.ui.components.HomeSlider
import com.homecore.smarthome.ui.components.IconTile
import com.homecore.smarthome.ui.components.SegmentedTabs
import com.homecore.smarthome.ui.components.label
import com.homecore.smarthome.ui.theme.HomeColors
import com.homecore.smarthome.ui.theme.Lucide
import com.homecore.smarthome.ui.theme.mono
import androidx.compose.ui.text.style.TextOverflow
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.roundToInt

/** Shared device inspector: rendered inside a ModalBottomSheet (compact) or the side panel (expanded). */
@Composable
fun DeviceControlPanel(
    device: SmartDevice?,
    vm: SmartHomeViewModel,
    arabic: Boolean,
    pending: Boolean,
    onClose: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val s = LocalStrings.current
    if (device == null) {
        Box(modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
            Text(s.noDeviceSelected, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
        return
    }
    val editable by vm.supportsEditing.collectAsState()
    var editing by remember(device.id) { mutableStateOf(false) }
    if (editing) DeviceEditDialog(device, arabic, onSave = { n, r -> vm.updateDevice(device.id, n, r); editing = false }, onDismiss = { editing = false })
    Column(
        modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconTile(device.type.icon(), HomeColors.Cyan)
            Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                Text(device.displayName(arabic), style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(
                    listOf(device.protocol.label(), device.ipAddress, device.firmwareVersion.orEmpty()).filter { it.isNotBlank() }.joinToString(" · "),
                    fontFamily = mono, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
            if (editable) SquareIconButton(Lucide.Pencil, if (arabic) "تعديل" else "Edit") { editing = true }
            if (onClose != null) SquareIconButton(Lucide.X, s.dismiss, onClose)
        }
        if (device.isControllable) {
            val on = device.isOn
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                    .background(if (on) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.10f))
                    .clickable(enabled = device.isOnline && !pending) { vm.togglePower(device) }
                    .padding(vertical = 13.dp),
                horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically,
            ) {
                val fg = if (on) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface
                if (pending) androidx.compose.material3.CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = fg)
                else Icon(Lucide.Power, s.power, tint = fg, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(10.dp))
                Text(if (!device.isOnline) s.offline else if (on) s.on else s.off, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold, color = fg)
            }
        }

        when (device.type) {
            DeviceType.LIGHT -> LightControls(device, vm)
            DeviceType.AC -> AcControls(device, vm, arabic)
            DeviceType.SWITCH -> SwitchControls(device, vm, arabic)
            DeviceType.SENSOR -> SensorControls(device)
            DeviceType.CAMERA -> CameraControls(device, vm, arabic)
        }
        if (device.type != DeviceType.CAMERA) DeviceHistory(device, vm, arabic)
    }
}

/** 36dp rounded-xl icon button (close / edit in the inspector header). */
@Composable
private fun SquareIconButton(icon: androidx.compose.ui.graphics.vector.ImageVector, description: String, onClick: () -> Unit) {
    Box(
        Modifier.size(36.dp).clip(RoundedCornerShape(12.dp)).clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Icon(icon, description, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(16.dp)) }
}

/** Flat inspector section: muted label on the start, mono value on the end, then the control. */
@Composable
private fun Section(title: String, trailing: String? = null, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(title, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
            trailing?.let { Text(it, fontFamily = mono, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface) }
        }
        content()
    }
}

// ------------------------------------------ LIGHT ------------------------------------------

private val Presets = listOf("#FFD8A8", "#FFB36B", "#FFFFFF", "#4FD8EB", "#7CC7FF", "#8B7CF6", "#FF6B6B", "#5BE3A8", "#F472B6")

@Composable
private fun LightControls(d: SmartDevice, vm: SmartHomeViewModel) {
    val s = LocalStrings.current
    var brightness by remember(d.id) { mutableFloatStateOf((d.brightness ?: 0).toFloat()) }
    var kelvin by remember(d.id) { mutableFloatStateOf((d.colorTempKelvin ?: 4000).toFloat()) }
    var hue by remember(d.id) { mutableFloatStateOf(0f) }
    var dragging by remember { mutableStateOf(false) }
    LaunchedEffect(d.brightness, d.colorTempKelvin) {
        if (!dragging) { brightness = (d.brightness ?: 0).toFloat(); kelvin = (d.colorTempKelvin ?: 4000).toFloat() }
    }

    Section(s.brightness, "${brightness.roundToInt()}%") {
        HomeSlider(
            value = brightness, onValueChange = { dragging = true; brightness = it }, valueRange = 0f..100f,
            onValueChangeFinished = { dragging = false; vm.setBrightness(d, brightness.roundToInt()) },
        )
    }
    Section(s.colorTemperature, "${kelvin.roundToInt()}K") {
        HomeSlider(
            value = kelvin, onValueChange = { dragging = true; kelvin = it }, valueRange = 2700f..6500f,
            onValueChangeFinished = { dragging = false; vm.setColorTemp(d, (kelvin / 100).roundToInt() * 100) },
            trackBrush = Brush.horizontalGradient(listOf(HomeColors.Amber, Color.White, HomeColors.Ice)),
            thumbRing = HomeColors.Cyan,
        )
    }
    Section(if (s.color == "Color") "RGB Color" else s.color, d.rgbHex) {
        val hues = remember { (0..6).map { Color.hsv(it * 60f % 360f, 1f, 1f) } }
        HomeSlider(
            value = hue, onValueChange = { hue = it }, valueRange = 0f..359f,
            onValueChangeFinished = { vm.setRgb(d, Color.hsv(hue, 0.85f, 1f).toHex()) },
            trackBrush = Brush.horizontalGradient(hues), thumbRing = Color.hsv(hue, 0.85f, 1f),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
            Presets.forEach { hex ->
                val c = parseHex(hex) ?: Color.White
                val selected = d.rgbHex.equals(hex, ignoreCase = true)
                val shape = RoundedCornerShape(10.dp)
                Box(
                    Modifier.weight(1f).height(30.dp)
                        .then(if (selected) Modifier.border(2.dp, HomeColors.Cyan, shape).padding(3.dp) else Modifier)
                        .clip(if (selected) RoundedCornerShape(7.dp) else shape).background(c)
                        .clickable { vm.setRgb(d, hex) }
                )
            }
        }
    }
}

// ------------------------------------------ AC ---------------------------------------------

@Composable
private fun AcControls(d: SmartDevice, vm: SmartHomeViewModel, arabic: Boolean) {
    val s = LocalStrings.current
    val accent = d.accent()
    var temp by remember(d.id) { mutableStateOf(d.targetTempC ?: 24) }
    var dragging by remember { mutableStateOf(false) }
    LaunchedEffect(d.targetTempC) { if (!dragging) temp = d.targetTempC ?: 24 }
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl

    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
        HairlineDivider()
        Text(
            if (arabic) s.targetTemperature else "Target Temp", style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 16.dp),
        )
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            RoundStepButton(Lucide.Minus, "-") { if (temp > AC_MIN_TEMP) { temp--; vm.setTargetTemp(d, temp) } }
            Box(Modifier.size(168.dp), contentAlignment = Alignment.Center) {
                TemperatureDial(
                    value = temp, accent = if (d.isOn) accent else MaterialTheme.colorScheme.onSurfaceVariant,
                    mirrored = rtl,
                    onDrag = { dragging = true; temp = it },
                    onDragEnd = { dragging = false; vm.setTargetTemp(d, temp) },
                    modifier = Modifier.fillMaxSize(),
                )
                AnimatedContent(temp) { t -> Text("$t°", fontFamily = mono, fontSize = 36.sp, fontWeight = FontWeight.SemiBold) }
            }
            RoundStepButton(Lucide.Plus, "+") { if (temp < AC_MAX_TEMP) { temp++; vm.setTargetTemp(d, temp) } }
        }
        Text(
            (if (arabic) "حرارة الغرفة" else "Room Ambient") + ": ${d.ambientTempC?.let { formatOne(it) } ?: "-"}°C",
            style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Normal, color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(bottom = 16.dp),
        )
        HairlineDivider()
    }
    Section(s.mode) {
        SegmentedTabs(
            items = AcMode.entries, selected = d.acMode ?: AcMode.COOL, onSelect = { vm.setAcMode(d, it) },
            label = { it.label(arabic) }, fill = true, scrollable = false, modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun RoundStepButton(icon: androidx.compose.ui.graphics.vector.ImageVector, description: String, onClick: () -> Unit) {
    Box(
        Modifier.size(40.dp).clip(CircleShape).background(com.homecore.smarthome.ui.theme.LocalGlass.current.well)
            .border(1.dp, MaterialTheme.colorScheme.outline, CircleShape).clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Icon(icon, description, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurface) }
}

private fun AcMode.label(ar: Boolean) = when (this) {
    AcMode.COOL -> if (ar) "تبريد" else "Cool"
    AcMode.HEAT -> if (ar) "تدفئة" else "Heat"
    AcMode.FAN -> if (ar) "مروحة" else "Fan"
    AcMode.AUTO -> if (ar) "تلقائي" else "Auto"
}

/** 270° arc dial. Drag around the ring to pick 16–30 °C. */
@Composable
private fun TemperatureDial(
    value: Int, accent: Color, mirrored: Boolean,
    onDrag: (Int) -> Unit, onDragEnd: () -> Unit, modifier: Modifier,
) {
    val track = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)
    val fraction by animateFloatAsState((value - AC_MIN_TEMP).toFloat() / (AC_MAX_TEMP - AC_MIN_TEMP))
    Canvas(
        modifier.pointerInput(mirrored) {
            fun pick(p: Offset) {
                val c = Offset(size.width / 2f, size.height / 2f)
                var deg = (atan2(p.y - c.y, p.x - c.x) * 180 / PI).toFloat()   // -180..180, 0 = east
                if (mirrored) deg = 180f - deg
                var fromStart = (deg - 135f + 360f) % 360f                       // arc starts at 135°
                if (fromStart > 270f) fromStart = if (fromStart > 315f) 0f else 270f
                val t = AC_MIN_TEMP + (fromStart / 270f * (AC_MAX_TEMP - AC_MIN_TEMP)).roundToInt()
                onDrag(t.coerceIn(AC_MIN_TEMP, AC_MAX_TEMP))
            }
            detectDragGestures(onDragStart = ::pick, onDragEnd = onDragEnd, onDragCancel = onDragEnd) { change, _ -> pick(change.position) }
        }
    ) {
        val stroke = 8.dp.toPx()
        val inset = stroke / 2 + 4.dp.toPx()
        val arcSize = Size(size.width - inset * 2, size.height - inset * 2)
        val topLeft = Offset(inset, inset)
        val start = 135f
        drawArc(track, start, 270f, false, topLeft, arcSize, style = Stroke(stroke, cap = StrokeCap.Round))
        val sweep = 270f * fraction
        drawArc(
            accent,
            if (mirrored) start + 270f - sweep else start, sweep, false, topLeft, arcSize,
            style = Stroke(stroke, cap = StrokeCap.Round),
        )
    }
}

// ------------------------------------------ SWITCH -----------------------------------------

@Composable
private fun SwitchControls(d: SmartDevice, vm: SmartHomeViewModel, arabic: Boolean) {
    val s = LocalStrings.current
    val energy by vm.energyKwh.collectAsState()
    val history = remember(d.id) { mutableStateListOf<Float>() }
    LaunchedEffect(d.powerWatts) {
        history.add((d.powerWatts ?: 0.0).toFloat())
        if (history.size > 40) history.removeAt(0)
    }
    val accent = HomeColors.Amber
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        HairlineDivider()
        Row(Modifier.fillMaxWidth()) {
            Stat(s.power, "${if (d.isOn) (d.powerWatts ?: 0.0).roundToInt() else 0} W", accent, Modifier.weight(1f))
            Stat(if (arabic) "اليوم" else "Daily", energy[d.id]?.let { com.homecore.smarthome.ui.components.formatKwh(it) } ?: "—", MaterialTheme.colorScheme.onSurface, Modifier.weight(1f))
        }
        Section(s.consumption) {
            Canvas(Modifier.fillMaxWidth().height(64.dp)) {
                if (history.size < 2) return@Canvas
                val max = (history.maxOrNull() ?: 1f).coerceAtLeast(1f) * 1.15f
                val step = size.width / (history.size - 1)
                val path = Path()
                history.forEachIndexed { i, v ->
                    val x = i * step; val y = size.height - v / max * size.height
                    if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                val fill = Path().apply { addPath(path); lineTo(size.width, size.height); lineTo(0f, size.height); close() }
                drawPath(fill, Brush.verticalGradient(listOf(accent.copy(alpha = 0.3f), Color.Transparent)))
                drawPath(path, accent, style = Stroke(2.dp.toPx(), cap = StrokeCap.Round))
            }
        }
    }
}

@Composable
private fun Stat(label: String, value: String, color: Color, modifier: Modifier = Modifier, icon: androidx.compose.ui.graphics.vector.ImageVector? = null, iconTint: Color = color) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        if (icon != null) { Icon(icon, null, tint = iconTint, modifier = Modifier.size(20.dp)); Spacer(Modifier.width(12.dp)) }
        Column {
            Text(label, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Normal, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(value, fontFamily = mono, fontSize = 18.sp, fontWeight = FontWeight.SemiBold, color = color, modifier = Modifier.padding(top = 2.dp))
        }
    }
}

// ------------------------------------------ SENSOR -----------------------------------------

@Composable
private fun SensorControls(d: SmartDevice) {
    val s = LocalStrings.current
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        HairlineDivider()
        Row(Modifier.fillMaxWidth()) {
            Stat(s.temperature, d.temperatureC?.let { "${formatOne(it)}°C" } ?: "—", MaterialTheme.colorScheme.onSurface, Modifier.weight(1f), Lucide.Thermometer, HomeColors.Coral)
            Stat(s.humidity, d.humidityPercent?.let { "$it%" } ?: "—", MaterialTheme.colorScheme.onSurface, Modifier.weight(1f), Lucide.Droplets, HomeColors.Ice)
        }
        HairlineDivider()
        Section(s.battery, "${d.batteryPercent ?: "-"}%") {
            Box(Modifier.fillMaxWidth().height(6.dp).clip(CircleShape).background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.10f))) {
                Box(Modifier.fillMaxWidth((d.batteryPercent ?: 0) / 100f).height(6.dp).clip(CircleShape).background(HomeColors.Mint))
            }
            Text(s.readOnly, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

// ------------------------------------------ HISTORY / LOGBOOK ------------------------------

@Composable
private fun DeviceHistory(d: SmartDevice, vm: SmartHomeViewModel, arabic: Boolean) {
    val history by vm.history.collectAsState()
    val logbook by vm.logbook.collectAsState()
    val unit = when (d.type) { DeviceType.SWITCH -> " W"; DeviceType.LIGHT -> "%"; else -> "°" }
    val color = when (d.type) { DeviceType.SENSOR -> HomeColors.Coral; DeviceType.SWITCH -> HomeColors.Amber; else -> HomeColors.Cyan }
    HairlineDivider()
    Section(if (arabic) "السجل التاريخي" else "History") {
        HistoryChart(history[d.id].orEmpty(), color, unit)
    }
    HairlineDivider()
    Section(if (arabic) "سجل الأحداث" else "Logbook") {
        LogbookList(logbook.filter { it.deviceId == d.id }, arabic, max = 12)
    }
}


/** Rename a device and move it to another room — kept locally even when the device re-announces itself. */
@Composable
private fun DeviceEditDialog(device: SmartDevice, arabic: Boolean, onSave: (String, RoomId) -> Unit, onDismiss: () -> Unit) {
    var name by remember { mutableStateOf(device.displayName(arabic)) }
    var room by remember { mutableStateOf(device.room) }
    androidx.compose.ui.window.Dialog(onDismissRequest = onDismiss) {
        com.homecore.smarthome.ui.components.GlassPanel(Modifier.widthIn(max = 440.dp).fillMaxWidth(), strong = true, opaque = true, contentPadding = 20.dp) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(if (arabic) "تعديل الجهاز" else "Edit device", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                androidx.compose.material3.OutlinedTextField(name, { name = it }, label = { Text(if (arabic) "الاسم" else "Name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Text(if (arabic) "الغرفة" else "Room", style = MaterialTheme.typography.labelLarge)
                androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    RoomId.entries.filter { it != RoomId.ALL }.forEach { r ->
                        androidx.compose.material3.FilterChip(selected = room == r, onClick = { room = r }, label = { Text(if (arabic) r.labelAr else r.labelEn) })
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    com.homecore.smarthome.ui.components.TextButton(onClick = onDismiss) { Text(if (arabic) "إلغاء" else "Cancel") }
                    com.homecore.smarthome.ui.components.Button(onClick = { onSave(name.trim(), room) }, enabled = name.isNotBlank()) { Text(if (arabic) "حفظ" else "Save") }
                }
            }
        }
    }
}

// ------------------------------------------ CAMERA ------------------------------------------

@Composable
private fun CameraControls(d: SmartDevice, vm: SmartHomeViewModel, arabic: Boolean) {
    var muted by remember(d.id) { mutableStateOf(true) }
    var fullscreen by remember(d.id) { mutableStateOf(false) }
    var notice by remember(d.id) { mutableStateOf<CaptureNotice?>(null) }
    val scope = rememberCoroutineScope()
    val native = d.streamKind == CameraStreamKind.RTSP || d.streamKind == CameraStreamKind.HLS
    val v720 = d.streamKind == CameraStreamKind.V720
    val pvCam by remember(d.id) { PvCameras.observe(d.id) }.collectAsState(PvCameras.get(d.id))
    val canListen = (native && nativeVideoSupported && d.hasAudio != false) || (v720 && pcmPlaybackSupported)
    // One picture source for the inline view AND the fullscreen dialog (V720 / MJPEG / snapshots): opening fullscreen
    // reuses it instead of tearing the stream down and re-subscribing — that hand-over is what left fullscreen spinning.
    // Half-duplex talk-back: the camera's own audio is muted while the mic button is held.
    val talk = rememberTalkController(d.id)
    val feed = rememberCameraFeed(d, muted || talk.talking)
    val talkIssue = talk.issue
    LaunchedEffect(talkIssue) { if (talkIssue != null) talk.issueText(arabic)?.let { notice = CaptureNotice(it, isError = true) } }
    val recorder = remember(d.id) { CameraRecorder() }
    val name = d.displayName(arabic)
    val recordingText = if (arabic) "الفيديو" else "Video"
    // Closing the panel mid-recording still saves the clip (reported through the app snackbar).
    DisposableEffect(recorder) {
        onDispose {
            if (recorder.recording) captureScope.launch {
                val r = recorder.stop()
                vm.notify(r.toNotice(arabic, recordingText).text, r.isFailure)
            }
        }
    }
    val canPhoto = feed != null
    val canRecord = feed?.canRecord == true && MediaSaver.supportsRecording
    fun photo() {
        val f = feed ?: return
        scope.launch { notice = runCatching { savePhoto(f, name) }.toNotice(arabic, if (arabic) "الصورة" else "Photo") }
    }
    fun toggleRecord() {
        val f = feed ?: return
        // stop() runs on captureScope so leaving the screen mid-save can't cancel it half-way.
        if (recorder.recording) scope.launch { notice = captureScope.async { recorder.stop() }.await().toNotice(arabic, recordingText) }
        else recorder.start(f, name) { r -> notice = r.toNotice(arabic, recordingText) }
    }

    @Composable
    fun Picture(modifier: Modifier) {
        if (feed != null) CameraFeedView(feed, modifier) else CameraView(d, modifier, muted = muted)
    }

    Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(RoundedCornerShape(12.dp)).background(Color.Black).border(1.dp, Color.White.copy(alpha = 0.10f), RoundedCornerShape(12.dp))) {
        // RTSP/HLS: only one platform player at a time, so the inline one is released while fullscreen plays.
        if (!fullscreen || feed != null) Picture(Modifier.fillMaxSize())
        RecordingBadge(recorder, arabic, Modifier.align(Alignment.TopStart).padding(10.dp))
    }
    if (fullscreen) {
        Dialog(
            onDismissRequest = { fullscreen = false },
            properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false),
        ) {
            Box(Modifier.fillMaxSize().background(Color.Black)) {
                Picture(Modifier.fillMaxSize())
                RecordingBadge(recorder, arabic, Modifier.align(Alignment.TopStart).padding(16.dp))
                Row(Modifier.align(Alignment.TopEnd).padding(12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (v720) HoldToTalkButton(talk, arabic, enabled = d.isOnline && micCaptureSupported, compact = true)
                    if (canListen) FilledTonalIconButton(onClick = { muted = !muted }) {
                        Icon(if (muted) Icons.AutoMirrored.Rounded.VolumeOff else Icons.AutoMirrored.Rounded.VolumeUp, if (muted) (if (arabic) "استماع" else "Listen") else (if (arabic) "كتم" else "Mute"))
                    }
                    if (canPhoto) FilledTonalIconButton(onClick = ::photo) { Icon(Icons.Rounded.PhotoCamera, if (arabic) "التقاط صورة" else "Take photo") }
                    pvCam?.let { cam -> PvFullscreenButtons(cam, arabic) { notice = it } }
                    if (canRecord) FilledTonalIconButton(enabled = !recorder.saving, onClick = ::toggleRecord) {
                        Icon(if (recorder.recording) Icons.Rounded.Stop else Icons.Rounded.FiberManualRecord, if (recorder.recording) (if (arabic) "إيقاف التسجيل" else "Stop recording") else (if (arabic) "تسجيل فيديو" else "Record video"),
                            tint = if (recorder.recording) HomeColors.Coral else LocalContentColor.current)
                    }
                    FilledTonalIconButton(onClick = { fullscreen = false }) { Icon(Icons.Rounded.FullscreenExit, if (arabic) "إغلاق ملء الشاشة" else "Exit fullscreen") }
                }
                CaptureNoticeBar(notice, arabic, onDismiss = { notice = null }, Modifier.align(Alignment.BottomCenter).padding(16.dp).widthIn(max = 520.dp))
            }
        }
    }
    androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (canListen) FilledTonalButton(onClick = { muted = !muted }) {
            Icon(if (muted) Lucide.VolumeX else Lucide.Volume2, null, Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
            Text(if (muted) (if (arabic) "استماع" else "Listen") else (if (arabic) "كتم" else "Mute"))
        }
        FilledTonalButton(onClick = { fullscreen = true }) {
            Icon(Lucide.Maximize, null, Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
            Text(if (arabic) "ملء الشاشة" else "Fullscreen")
        }
        if (canPhoto) FilledTonalButton(onClick = ::photo) {
            Icon(Lucide.Camera, null, Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
            Text(if (arabic) "صورة" else "Photo")
        }
        if (canRecord) FilledTonalButton(enabled = !recorder.saving, onClick = ::toggleRecord) {
            Icon(if (recorder.recording) Icons.Rounded.Stop else Icons.Rounded.FiberManualRecord, null, Modifier.size(18.dp), tint = HomeColors.Coral)
            Spacer(Modifier.width(6.dp))
            Text(
                if (recorder.recording) (if (arabic) "إيقاف " else "Stop ") + rememberElapsed(recorder.startedAtMs, true)
                else if (arabic) "تسجيل" else "Record",
            )
        }
    }
    if (!fullscreen) CaptureNoticeBar(notice, arabic, onDismiss = { notice = null }, Modifier.fillMaxWidth())
    if (feed != null && !feed.canRecord) Text(
        if (arabic) "هذه الكاميرا تعطي لقطات فقط: التقاط الصور متاح، وتسجيل الفيديو يحتاج بث MJPEG." else "This camera gives snapshots only: photos work, video recording needs an MJPEG stream.",
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    if (feed != null && feed.canRecord && !MediaSaver.supportsRecording) Text(
        if (arabic) "تسجيل الفيديو غير متاح في المتصفح؛ استخدم تطبيق أندرويد أو iOS أو سطح المكتب." else "Video recording isn't available in the browser; use the Android, iOS or desktop app.",
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    if (native && pvCam == null) Text(
        if (arabic) "الصور والتسجيل متاحة لكاميرات V720 وMJPEG؛ بث RTSP/HLS يُعرض فقط." else "Photo and recording work for V720 and MJPEG cameras; RTSP/HLS streams are view-only.",
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    val pv = pvCam
    if (v720) V720Controls(d, vm, arabic, talk, onNotice = { notice = it })
    else if (pv != null) PvControls(d, pv, vm, arabic, onNotice = { notice = it })
    else Section(if (arabic) "البث" else "Stream", d.streamKind?.name) {
        listOfNotNull(
            d.streamUrl?.let { (if (arabic) "الفيديو: " else "Video: ") + redactCredentials(it) },
            d.snapshotUrl?.let { (if (arabic) "اللقطة: " else "Snapshot: ") + redactCredentials(it) },
            if (d.hasAudio == true) (if (arabic) "الكاميرا تدعم الصوت (الميكروفون)" else "Camera has audio (microphone)") else null,
            if (native && !nativeVideoSupported) (if (arabic) "البث المباشر RTSP متاح على أندرويد؛ هنا تُعرض لقطات." else "RTSP live view plays on Android; this platform shows snapshots.") else null,
        ).forEach { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    }
}

/** Runs a PV camera command, reporting failures (and optional success text) in the panel's notice bar. */
private fun pvRun(scope: kotlinx.coroutines.CoroutineScope, onNotice: (CaptureNotice) -> Unit, ok: String? = null, block: suspend () -> Unit) {
    scope.launch {
        runCatching { block() }
            .onSuccess { ok?.let { onNotice(CaptureNotice(it)) } }
            .onFailure { if (it !is kotlinx.coroutines.CancellationException) onNotice(CaptureNotice(it.message ?: "Error", isError = true)) }
    }
}

/** Elapsed camera-side recording time, ticking locally between polls. */
@Composable
private fun pvElapsed(st: PvState): String =
    rememberElapsed(st.recordingSampledAt - (st.recordSeconds ?: 0) * 1000, st.recording)

/** Record / photo in the fullscreen view (the picture is the camera's own RTSP stream; files land on its SD card). */
@Composable
private fun PvFullscreenButtons(cam: PvCamera, arabic: Boolean, onNotice: (CaptureNotice) -> Unit) {
    val st by cam.state.collectAsState()
    val scope = rememberCoroutineScope()
    FilledTonalIconButton(enabled = st.connected && !st.busy, onClick = {
        pvRun(scope, onNotice, if (arabic) "تم التقاط صورة على بطاقة الكاميرا" else "Photo taken on the camera's SD card") { cam.takePhoto() }
    }) { Icon(Icons.Rounded.PhotoCamera, if (arabic) "التقاط صورة" else "Take photo") }
    FilledTonalIconButton(enabled = st.connected && !st.busy, onClick = { pvRun(scope, onNotice) { cam.setRecording(!st.recording) } }) {
        Icon(if (st.recording) Icons.Rounded.Stop else Icons.Rounded.FiberManualRecord, if (st.recording) (if (arabic) "إيقاف التسجيل" else "Stop recording") else (if (arabic) "تسجيل فيديو" else "Record video"), tint = HomeColors.Coral)
    }
}

/** LawMate PV (Novatek) camera: record / photo onto its SD card, settings, battery & card status, SD browser. */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun PvControls(d: SmartDevice, cam: PvCamera, vm: SmartHomeViewModel, arabic: Boolean, onNotice: (CaptureNotice) -> Unit) {
    val st by cam.state.collectAsState()
    val paused by cam.streamPaused.collectAsState()
    val scope = rememberCoroutineScope()
    var sdOpen by remember(d.id) { mutableStateOf(false) }
    var confirmFormat by remember(d.id) { mutableStateOf(false) }
    val ready = d.isOnline && st.connected && !st.busy
    if (sdOpen) PvSdCardDialog(cam, d.displayName(arabic), arabic, onDismiss = { sdOpen = false }, onNotice = onNotice)
    Section(if (arabic) "كاميرا PV" else "PV camera", st.model ?: "Novatek") {
        androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            FilledTonalButton(enabled = ready, onClick = { pvRun(scope, onNotice) { cam.setRecording(!st.recording) } }) {
                Icon(if (st.recording) Icons.Rounded.Stop else Icons.Rounded.FiberManualRecord, null, Modifier.size(18.dp), tint = HomeColors.Coral)
                Spacer(Modifier.width(6.dp))
                Text(if (st.recording) (if (arabic) "إيقاف " else "Stop ") + pvElapsed(st) else if (arabic) "تسجيل على البطاقة" else "Record to SD")
            }
            FilledTonalButton(enabled = ready && !st.recording, onClick = {
                pvRun(scope, onNotice, if (arabic) "تم التقاط صورة على بطاقة الكاميرا" else "Photo taken on the camera's SD card") { cam.takePhoto() }
            }) {
                Icon(Lucide.Camera, null, Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text(if (arabic) "صورة" else "Photo")
            }
            FilledTonalButton(enabled = d.isOnline && st.connected, onClick = { sdOpen = true }) {
                Icon(Lucide.Download, null, Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text(if (arabic) "بطاقة SD" else "SD card")
            }
        }
        if (paused || st.busy) Text(
            if (arabic) "يُرسَل الأمر للكاميرا… يتوقف البث المباشر لحظة ثم يعود." else "Sending to the camera… live view pauses for a moment, then reconnects.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary,
        )
        val s = st.settings
        val caps = st.capabilities
        androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            androidx.compose.material3.FilterChip(selected = s.micOn == true, enabled = ready, onClick = { pvRun(scope, onNotice) { cam.setMic(s.micOn != true) } },
                label = { Text(if (arabic) "الميكروفون في التسجيل" else "Record audio") })
            androidx.compose.material3.FilterChip(selected = s.datestampOn == true, enabled = ready, onClick = { pvRun(scope, onNotice) { cam.setDatestamp(s.datestampOn != true) } },
                label = { Text(if (arabic) "ختم التاريخ" else "Date stamp") })
            if (caps.motion) androidx.compose.material3.FilterChip(selected = s.motionOn == true, enabled = ready, onClick = { pvRun(scope, onNotice) { cam.setMotion(s.motionOn != true) } },
                label = { Text(if (arabic) "كشف الحركة" else "Motion detection") })
            if (caps.led) androidx.compose.material3.FilterChip(selected = st.ledOn == true, enabled = ready, onClick = { pvRun(scope, onNotice) { cam.setLed(st.ledOn != true) } },
                label = { Text(if (arabic) "ضوء الحالة (LED)" else "Status LED") })
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(if (arabic) "الدقة" else "Resolution", style = MaterialTheme.typography.labelMedium)
            caps.resolutions.forEachIndexed { i, label ->
                androidx.compose.material3.FilterChip(selected = s.resolution == i, enabled = ready && !st.recording,
                    onClick = { pvRun(scope, onNotice) { cam.setResolution(i) } }, label = { Text(label) })
            }
        }
        val fpsOptions = caps.fpsOptions(s.resolution)
        if (fpsOptions.size > 1) Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(if (arabic) "الإطارات" else "Frame rate", style = MaterialTheme.typography.labelMedium)
            fpsOptions.forEachIndexed { i, label ->
                androidx.compose.material3.FilterChip(selected = s.fps == i, enabled = ready && !st.recording,
                    onClick = { pvRun(scope, onNotice) { cam.setFps(i) } }, label = { Text(label) })
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            com.homecore.smarthome.ui.components.TextButton(enabled = ready, onClick = {
                pvRun(scope, onNotice, if (arabic) "تم ضبط ساعة الكاميرا" else "Camera clock set") { cam.syncTime() }
            }) { Text(if (arabic) "مزامنة الوقت" else "Sync time") }
            com.homecore.smarthome.ui.components.TextButton(enabled = ready && !st.recording, onClick = { confirmFormat = true }) {
                Text(if (arabic) "تهيئة البطاقة" else "Format SD", color = MaterialTheme.colorScheme.error)
            }
        }
        listOfNotNull(
            (if (arabic) "الطراز: " else "Model: ") + (st.model ?: if (arabic) "غير معروف" else "unknown") + (st.family?.let { " · ${it.label}" } ?: ""),
            st.firmware?.let { (if (arabic) "البرنامج الثابت: " else "Firmware: ") + it },
            (if (arabic) "البطارية: " else "Battery: ") + when {
                st.family == com.homecore.smarthome.integration.camera.pv.PvFamily.HISILICON && st.batteryPercent != null -> "${st.batteryPercent}%"
                else -> pvBatteryLabel(st.batteryLevel, arabic)
            } + if (st.charging == true && st.batteryLevel != 4) (if (arabic) " · قيد الشحن" else " · charging") else "",
            (if (arabic) "بطاقة SD: " else "SD card: ") + when {
                st.sdFull == true -> if (arabic) "ممتلئة" else "full"
                st.sdPresent == false -> if (arabic) "غير موجودة" else "not inserted"
                st.freeBytes != null && st.totalBytes != null && st.totalBytes!! > 0 ->
                    (if (arabic) "متاح " else "") + formatBytesShort(st.freeBytes!!) + (if (arabic) " من " else " free of ") + formatBytesShort(st.totalBytes!!)
                st.freeBytes != null -> formatBytesShort(st.freeBytes!!) + if (arabic) " متاح" else " free"
                else -> if (arabic) "غير معروف" else "unknown"
            },
            (if (arabic) "التسجيل: " else "Recording: ") + if (st.recording) (if (arabic) "يعمل " else "on · ") + pvElapsed(st) else (if (arabic) "متوقف" else "off"),
            if (!caps.events) (if (arabic) "الحالة تُحدَّث كل 15 ثانية" else "Status refreshes every 15 s")
            else if (st.eventsConnected) (if (arabic) "إشعارات الكاميرا: متصلة" else "Camera notifications: connected")
            else (if (arabic) "إشعارات الكاميرا (المنفذ 3333): غير متصلة" else "Camera notifications (port 3333): not connected"),
            if (arabic) "البث المباشر RTSP بلا صوت؛ يمكن تسجيل الصوت على البطاقة. التحدث عبر الكاميرا غير مدعوم." else "Live view is RTSP video without sound; audio can be recorded to the card. No talk-back.",
            if (!nativeVideoSupported) (if (arabic) "البث المباشر RTSP متاح على أندرويد؛ التحكم والبطاقة تعمل هنا." else "RTSP live view plays on Android; controls and the SD card work here.") else null,
        ).forEach { Text(it, style = MaterialTheme.typography.bodySmall, color = if (st.sdFull == true && it.contains("SD")) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant) }
    }
    if (confirmFormat) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { confirmFormat = false },
            title = { Text(if (arabic) "تهيئة بطاقة SD؟" else "Format the SD card?") },
            text = { Text(if (arabic) "سيُحذف كل ما على بطاقة الكاميرا نهائياً." else "Everything on the camera's card will be erased for good.") },
            confirmButton = {
                com.homecore.smarthome.ui.components.TextButton(onClick = {
                    confirmFormat = false
                    pvRun(scope, onNotice, if (arabic) "تمت تهيئة البطاقة" else "SD card formatted") { cam.formatSd() }
                }) { Text(if (arabic) "تهيئة" else "Format", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { com.homecore.smarthome.ui.components.TextButton(onClick = { confirmFormat = false }) { Text(if (arabic) "إلغاء" else "Cancel") } },
        )
    }
}
