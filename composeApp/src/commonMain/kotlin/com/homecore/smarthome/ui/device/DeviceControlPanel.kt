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
import com.homecore.smarthome.ui.camera.V720SdCardDialog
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
import androidx.compose.material3.FilledTonalButton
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
            Text(s.noDeviceSelected, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        return
    }
    val accent = device.accent()
    val editable by vm.supportsEditing.collectAsState()
    var editing by remember(device.id) { mutableStateOf(false) }
    if (editing) DeviceEditDialog(device, arabic, onSave = { n, r -> vm.updateDevice(device.id, n, r); editing = false }, onDismiss = { editing = false })
    Column(
        modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(52.dp).clip(CircleShape).background(accent.copy(alpha = 0.2f)), contentAlignment = Alignment.Center) {
                Icon(device.type.icon(), null, tint = accent)
            }
            Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                Text(device.displayName(arabic), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, maxLines = 2)
                Text(
                    "${if (arabic) device.room.labelAr else device.room.labelEn} · ${device.protocol.name} · ${device.ipAddress}",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (editable) IconButton(onClick = { editing = true }) { Icon(Icons.Rounded.Edit, if (arabic) "تعديل" else "Edit") }
            if (device.isControllable) {
                FilledIconButton(
                    onClick = { vm.togglePower(device) },
                    enabled = device.isOnline && !pending,
                    colors = IconButtonDefaults.filledIconButtonColors(
                        containerColor = if (device.isOn) accent else MaterialTheme.colorScheme.surfaceVariant,
                        contentColor = if (device.isOn) Color.Black else MaterialTheme.colorScheme.onSurface,
                    ),
                    modifier = Modifier.size(52.dp),
                ) { Icon(Icons.Rounded.PowerSettingsNew, s.power) }
            }
            if (onClose != null) IconButton(onClick = onClose) { Icon(Icons.Rounded.Close, s.dismiss) }
        }

        when (device.type) {
            DeviceType.LIGHT -> LightControls(device, vm)
            DeviceType.AC -> AcControls(device, vm, arabic)
            DeviceType.SWITCH -> SwitchControls(device)
            DeviceType.SENSOR -> SensorControls(device)
            DeviceType.CAMERA -> CameraControls(device, vm, arabic)
        }
        if (device.type != DeviceType.CAMERA) DeviceHistory(device, vm, arabic)
        Spacer(Modifier.height(12.dp))
    }
}

@Composable
private fun Section(title: String, trailing: String? = null, content: @Composable () -> Unit) {
    GlassPanel(Modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row {
                Text(title, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
                trailing?.let { Text(it, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold) }
            }
            content()
        }
    }
}

// ------------------------------------------ LIGHT ------------------------------------------

private val Presets = listOf("#FFFFFF", "#FFD8A8", "#FF6B6B", "#FFB74D", "#5BE3A8", "#4FD8EB", "#7CC7FF", "#8B7CF6", "#F472B6")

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
    val accent = d.accent()

    Section(s.brightness, "${brightness.roundToInt()}%") {
        Slider(
            value = brightness, onValueChange = { dragging = true; brightness = it }, valueRange = 0f..100f,
            onValueChangeFinished = { dragging = false; vm.setBrightness(d, brightness.roundToInt()) },
            colors = SliderDefaults.colors(thumbColor = accent, activeTrackColor = accent),
        )
    }
    Section(s.colorTemperature, "${kelvin.roundToInt()}K") {
        GradientSlider(Brush.horizontalGradient(listOf(kelvinColor(2700), kelvinColor(6500)))) {
        Slider(
            value = kelvin, onValueChange = { dragging = true; kelvin = it }, valueRange = 2700f..6500f,
            onValueChangeFinished = { dragging = false; vm.setColorTemp(d, (kelvin / 100).roundToInt() * 100) },
            colors = SliderDefaults.colors(thumbColor = kelvinColor(kelvin.toInt()), activeTrackColor = Color.Transparent, inactiveTrackColor = Color.Transparent),
        )
        }
    }
    Section(s.color, d.rgbHex) {
        val hues = remember { (0..6).map { Color.hsv(it * 60f % 360f, 1f, 1f) } }
        GradientSlider(Brush.horizontalGradient(hues)) {
        Slider(
            value = hue, onValueChange = { hue = it }, valueRange = 0f..359f,
            onValueChangeFinished = { vm.setRgb(d, Color.hsv(hue, 0.85f, 1f).toHex()) },
            colors = SliderDefaults.colors(thumbColor = Color.hsv(hue, 0.85f, 1f), activeTrackColor = Color.Transparent, inactiveTrackColor = Color.Transparent),
        )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Presets.forEach { hex ->
                val c = parseHex(hex) ?: Color.White
                val selected = d.rgbHex.equals(hex, ignoreCase = true)
                Box(
                    Modifier.size(28.dp).clip(CircleShape).background(c)
                        .border(if (selected) 3.dp else 1.dp, if (selected) MaterialTheme.colorScheme.primary else Color.White.copy(alpha = 0.2f), CircleShape)
                        .clickable { vm.setRgb(d, hex) }
                )
            }
        }
    }
}

/** Draws a gradient track and overlays a transparent-track Slider on it. */
@Composable
private fun GradientSlider(brush: Brush, slider: @Composable () -> Unit) {
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Box(Modifier.fillMaxWidth().padding(horizontal = 10.dp).height(10.dp).clip(CircleShape).background(brush))
        slider()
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

    Section(s.targetTemperature) {
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            TemperatureDial(
                value = temp, accent = if (d.isOn) accent else MaterialTheme.colorScheme.onSurfaceVariant,
                mirrored = rtl,
                onDrag = { dragging = true; temp = it },
                onDragEnd = { dragging = false; vm.setTargetTemp(d, temp) },
                modifier = Modifier.width(220.dp).aspectRatio(1f),
            )
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                AnimatedContent(temp) { t -> Text("$t°", fontSize = 56.sp, fontWeight = FontWeight.Light) }
                Text("${s.temperature}: ${d.ambientTempC}°", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
            FilledTonalIconButton(onClick = { if (temp > AC_MIN_TEMP) { temp--; vm.setTargetTemp(d, temp) } }) { Icon(Icons.Rounded.Remove, "-") }
            Text("$AC_MIN_TEMP° – $AC_MAX_TEMP°", Modifier.padding(horizontal = 24.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
            FilledTonalIconButton(onClick = { if (temp < AC_MAX_TEMP) { temp++; vm.setTargetTemp(d, temp) } }) { Icon(Icons.Rounded.Add, "+") }
        }
    }
    Section(s.mode) {
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            AcMode.entries.forEachIndexed { i, m ->
                SegmentedButton(
                    selected = d.acMode == m,
                    onClick = { vm.setAcMode(d, m) },
                    shape = SegmentedButtonDefaults.itemShape(i, AcMode.entries.size),
                ) { Text(m.label(arabic)) }
            }
        }
    }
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
        val stroke = 18.dp.toPx()
        val inset = stroke / 2 + 4.dp.toPx()
        val arcSize = Size(size.width - inset * 2, size.height - inset * 2)
        val topLeft = Offset(inset, inset)
        val start = 135f
        drawArc(track, start, 270f, false, topLeft, arcSize, style = Stroke(stroke, cap = StrokeCap.Round))
        val sweep = 270f * fraction
        drawArc(
            Brush.sweepGradient(listOf(accent.copy(alpha = 0.4f), accent, accent.copy(alpha = 0.4f))),
            if (mirrored) start + 270f - sweep else start, sweep, false, topLeft, arcSize,
            style = Stroke(stroke, cap = StrokeCap.Round),
        )
    }
}

// ------------------------------------------ SWITCH -----------------------------------------

@Composable
private fun SwitchControls(d: SmartDevice) {
    val s = LocalStrings.current
    val history = remember(d.id) { mutableStateListOf<Float>() }
    LaunchedEffect(d.powerWatts) {
        history.add((d.powerWatts ?: 0.0).toFloat())
        if (history.size > 40) history.removeAt(0)
    }
    val accent = d.accent()
    Section(s.consumption) {
        Row(verticalAlignment = Alignment.Bottom) {
            Text(formatOne(d.powerWatts ?: 0.0), fontSize = 48.sp, fontWeight = FontWeight.Light, color = if (d.isOn) accent else MaterialTheme.colorScheme.onSurfaceVariant)
            Text(" W", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(bottom = 10.dp))
        }
        Canvas(Modifier.fillMaxWidth().height(80.dp)) {
            if (history.size < 2) return@Canvas
            val max = (history.maxOrNull() ?: 1f).coerceAtLeast(1f) * 1.15f
            val step = size.width / (history.size - 1)
            val path = Path()
            history.forEachIndexed { i, v ->
                val x = i * step; val y = size.height - v / max * size.height
                if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            val fill = Path().apply { addPath(path); lineTo(size.width, size.height); lineTo(0f, size.height); close() }
            drawPath(fill, Brush.verticalGradient(listOf(accent.copy(alpha = 0.35f), Color.Transparent)))
            drawPath(path, accent, style = Stroke(2.dp.toPx(), cap = StrokeCap.Round))
        }
    }
}

// ------------------------------------------ SENSOR -----------------------------------------

@Composable
private fun SensorControls(d: SmartDevice) {
    val s = LocalStrings.current
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Gauge(s.temperature, "${d.temperatureC ?: "-"}°C", (((d.temperatureC ?: 0.0) - 10) / 30).toFloat(), Color(0xFFFFB74D), Modifier.weight(1f))
        Gauge(s.humidity, "${d.humidityPercent ?: "-"}%", (d.humidityPercent ?: 0) / 100f, Color(0xFF7CC7FF), Modifier.weight(1f))
    }
    Section(s.battery, "${d.batteryPercent ?: "-"}%") {
        Box(Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp)).background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))) {
            Box(Modifier.fillMaxWidth((d.batteryPercent ?: 0) / 100f).height(8.dp).background(Color(0xFF5BE3A8)))
        }
        Text(s.readOnly, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun Gauge(label: String, value: String, fraction: Float, color: Color, modifier: Modifier) {
    val f by animateFloatAsState(fraction.coerceIn(0f, 1f))
    val track = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)
    GlassPanel(modifier) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
            Box(contentAlignment = Alignment.Center, modifier = Modifier.size(110.dp)) {
                Canvas(Modifier.size(110.dp)) {
                    val st = Stroke(10.dp.toPx(), cap = StrokeCap.Round)
                    drawArc(track, 0f, 360f, false, style = st)
                    drawArc(color, -90f, 360f * f, false, style = st)
                }
                Text(value, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            }
            Spacer(Modifier.height(8.dp))
            Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

// ------------------------------------------ HISTORY / LOGBOOK ------------------------------

@Composable
private fun DeviceHistory(d: SmartDevice, vm: SmartHomeViewModel, arabic: Boolean) {
    val history by vm.history.collectAsState()
    val logbook by vm.logbook.collectAsState()
    val unit = when (d.type) { DeviceType.SWITCH -> " W"; DeviceType.LIGHT -> "%"; else -> "°" }
    Section(if (arabic) "السجل التاريخي" else "History") {
        HistoryChart(history[d.id].orEmpty(), d.accent(), unit)
    }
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
                    androidx.compose.material3.TextButton(onClick = onDismiss) { Text(if (arabic) "إلغاء" else "Cancel") }
                    androidx.compose.material3.Button(onClick = { onSave(name.trim(), room) }, enabled = name.isNotBlank()) { Text(if (arabic) "حفظ" else "Save") }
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
    val feed = rememberCameraFeed(d, muted)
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

    Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(RoundedCornerShape(20.dp)).background(Color.Black)) {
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
                    if (canListen) FilledTonalIconButton(onClick = { muted = !muted }) {
                        Icon(if (muted) Icons.AutoMirrored.Rounded.VolumeOff else Icons.AutoMirrored.Rounded.VolumeUp, if (muted) (if (arabic) "استماع" else "Listen") else (if (arabic) "كتم" else "Mute"))
                    }
                    if (canPhoto) FilledTonalIconButton(onClick = ::photo) { Icon(Icons.Rounded.PhotoCamera, if (arabic) "التقاط صورة" else "Take photo") }
                    pvCam?.let { cam -> PvFullscreenButtons(cam, arabic) { notice = it } }
                    if (canRecord) FilledTonalIconButton(enabled = !recorder.saving, onClick = ::toggleRecord) {
                        Icon(if (recorder.recording) Icons.Rounded.Stop else Icons.Rounded.FiberManualRecord, if (recorder.recording) (if (arabic) "إيقاف التسجيل" else "Stop recording") else (if (arabic) "تسجيل فيديو" else "Record video"),
                            tint = if (recorder.recording) Color(0xFFE53935) else LocalContentColor.current)
                    }
                    FilledTonalIconButton(onClick = { fullscreen = false }) { Icon(Icons.Rounded.FullscreenExit, if (arabic) "إغلاق ملء الشاشة" else "Exit fullscreen") }
                }
                CaptureNoticeBar(notice, arabic, onDismiss = { notice = null }, Modifier.align(Alignment.BottomCenter).padding(16.dp).widthIn(max = 520.dp))
            }
        }
    }
    androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (canListen) FilledTonalButton(onClick = { muted = !muted }) {
            Icon(if (muted) Icons.Rounded.MicOff else Icons.Rounded.Mic, null, Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text(if (muted) (if (arabic) "استماع" else "Listen") else (if (arabic) "كتم" else "Mute"))
        }
        FilledTonalButton(onClick = { fullscreen = true }) {
            Icon(Icons.Rounded.Fullscreen, null, Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text(if (arabic) "ملء الشاشة" else "Fullscreen")
        }
        if (canPhoto) FilledTonalButton(onClick = ::photo) {
            Icon(Icons.Rounded.PhotoCamera, null, Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text(if (arabic) "صورة" else "Photo")
        }
        if (canRecord) FilledTonalButton(enabled = !recorder.saving, onClick = ::toggleRecord) {
            Icon(if (recorder.recording) Icons.Rounded.Stop else Icons.Rounded.FiberManualRecord, null, Modifier.size(18.dp), tint = Color(0xFFE53935))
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
    if (v720) V720Controls(d, vm, arabic, onNotice = { notice = it })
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

/** Naxclow V720 extras: IR night LED, image flip, reboot, and what the camera told us about itself. */
@Composable
private fun V720Controls(d: SmartDevice, vm: SmartHomeViewModel, arabic: Boolean, onNotice: (CaptureNotice) -> Unit) {
    var confirmReboot by remember(d.id) { mutableStateOf(false) }
    var sdOpen by remember(d.id) { mutableStateOf(false) }
    val stream by remember(d.id) { V720Streams.observe(d.id) }.collectAsState(V720Streams.get(d.id))
    val sdFallback = remember { kotlinx.coroutines.flow.MutableStateFlow(V720SdState()) }
    val sd by (stream?.sdState ?: sdFallback).collectAsState()
    val scope = rememberCoroutineScope()
    stream?.let { st -> if (sdOpen) V720SdCardDialog(st, d.displayName(arabic), arabic, onDismiss = { sdOpen = false }, onNotice = onNotice) }
    Section(if (arabic) "كاميرا V720" else "V720 camera", if (arabic) "تجريبي" else "Experimental") {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            androidx.compose.material3.FilterChip(
                selected = d.irLedOn == true, enabled = d.isOnline,
                onClick = { vm.send(DeviceCommand(d.id, cameraAction = if (d.irLedOn == true) CameraAction.IR_OFF else CameraAction.IR_ON)) },
                label = { Text(if (arabic) "رؤية ليلية (IR)" else "Night IR") },
            )
            androidx.compose.material3.FilterChip(
                selected = d.imageFlipped == true, enabled = d.isOnline,
                onClick = { vm.send(DeviceCommand(d.id, cameraAction = if (d.imageFlipped == true) CameraAction.FLIP_OFF else CameraAction.FLIP_ON)) },
                label = { Text(if (arabic) "قلب الصورة" else "Flip image") },
            )
            androidx.compose.material3.TextButton(enabled = d.isOnline, onClick = { confirmReboot = true }) {
                Text(if (arabic) "إعادة تشغيل" else "Reboot")
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            FilledTonalButton(enabled = d.isOnline && stream != null && !sd.busy, onClick = { sdOpen = true }) {
                Icon(Icons.Rounded.SdCard, null, Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(if (arabic) "بطاقة SD" else "SD card")
            }
            androidx.compose.material3.FilterChip(
                selected = sd.recording == true, enabled = d.isOnline && stream != null && sd.present != false,
                onClick = {
                    val st = stream ?: return@FilterChip
                    scope.launch {
                        runCatching { st.setSdRecording(sd.recording != true) }
                            .onFailure { onNotice(CaptureNotice(it.message ?: "Error", isError = true)) }
                    }
                },
                label = { Text(if (arabic) "التسجيل على بطاقة الكاميرا" else "Record on camera SD") },
            )
        }
        listOfNotNull(
            d.streamUrl?.substringAfterLast('/')?.takeIf { it.isNotBlank() && it != "deadbeef" }?.let { (if (arabic) "معرّف الكاميرا: " else "Camera ID: ") + it },
            d.model?.let { (if (arabic) "الطراز: " else "Model: ") + it },
            (if (arabic) "البرنامج الثابت: " else "Firmware: ") + (d.firmwareVersion ?: if (arabic) "غير معروف" else "unknown"),
            d.batteryPercent?.let { (if (arabic) "البطارية: " else "Battery: ") + "$it%" },
            (if (arabic) "بطاقة SD: " else "SD card: ") + when (sd.present) {
                true -> if (arabic) "موجودة" else "inserted"
                false -> if (arabic) "غير موجودة" else "not detected"
                null -> if (arabic) "غير معروف" else "unknown"
            } + if (sd.busy) (if (arabic) " · قيد الاستخدام (البث متوقف)" else " · in use (live view paused)") else "",
            if (arabic) "«التسجيل على بطاقة الكاميرا» يرسل الأمر 209 (sdCardReco) — موثّق لوضع السحابة ولم يُختبر في وضع AP." else "\"Record on camera SD\" sends command 209 (sdCardReco) — documented for cloud mode, untested in AP mode.",
            if (pcmPlaybackSupported) (if (arabic) "الصوت: ميكروفون الكاميرا (G.711، 8 كيلوهرتز)" else "Audio: camera microphone (G.711, 8 kHz)")
            else (if (arabic) "الاستماع غير مدعوم على هذه المنصة بعد" else "Listening isn't supported on this platform yet"),
            if (arabic) "التحدث عبر الكاميرا: غير مدعوم بعد" else "Talk-back: not supported yet",
        ).forEach { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    }
    if (confirmReboot) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { confirmReboot = false },
            title = { Text(if (arabic) "إعادة تشغيل الكاميرا؟" else "Reboot camera?") },
            confirmButton = {
                androidx.compose.material3.TextButton(onClick = {
                    confirmReboot = false
                    vm.send(DeviceCommand(d.id, cameraAction = CameraAction.REBOOT))
                }) { Text(if (arabic) "إعادة تشغيل" else "Reboot") }
            },
            dismissButton = {
                androidx.compose.material3.TextButton(onClick = { confirmReboot = false }) { Text(if (arabic) "إلغاء" else "Cancel") }
            },
        )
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
        Icon(if (st.recording) Icons.Rounded.Stop else Icons.Rounded.FiberManualRecord, if (st.recording) (if (arabic) "إيقاف التسجيل" else "Stop recording") else (if (arabic) "تسجيل فيديو" else "Record video"), tint = Color(0xFFE53935))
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
                Icon(if (st.recording) Icons.Rounded.Stop else Icons.Rounded.FiberManualRecord, null, Modifier.size(18.dp), tint = Color(0xFFE53935))
                Spacer(Modifier.width(6.dp))
                Text(if (st.recording) (if (arabic) "إيقاف " else "Stop ") + pvElapsed(st) else if (arabic) "تسجيل على البطاقة" else "Record to SD")
            }
            FilledTonalButton(enabled = ready && !st.recording, onClick = {
                pvRun(scope, onNotice, if (arabic) "تم التقاط صورة على بطاقة الكاميرا" else "Photo taken on the camera's SD card") { cam.takePhoto() }
            }) {
                Icon(Icons.Rounded.PhotoCamera, null, Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(if (arabic) "صورة" else "Photo")
            }
            FilledTonalButton(enabled = d.isOnline && st.connected, onClick = { sdOpen = true }) {
                Icon(Icons.Rounded.SdCard, null, Modifier.size(18.dp))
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
            androidx.compose.material3.TextButton(enabled = ready, onClick = {
                pvRun(scope, onNotice, if (arabic) "تم ضبط ساعة الكاميرا" else "Camera clock set") { cam.syncTime() }
            }) { Text(if (arabic) "مزامنة الوقت" else "Sync time") }
            androidx.compose.material3.TextButton(enabled = ready && !st.recording, onClick = { confirmFormat = true }) {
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
                androidx.compose.material3.TextButton(onClick = {
                    confirmFormat = false
                    pvRun(scope, onNotice, if (arabic) "تمت تهيئة البطاقة" else "SD card formatted") { cam.formatSd() }
                }) { Text(if (arabic) "تهيئة" else "Format", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { androidx.compose.material3.TextButton(onClick = { confirmFormat = false }) { Text(if (arabic) "إلغاء" else "Cancel") } },
        )
    }
}
