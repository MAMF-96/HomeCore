package com.homecore.smarthome.ui.cameras

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.BatteryAlert
import androidx.compose.material.icons.rounded.BatteryFull
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.FiberManualRecord
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.OpenInNew
import androidx.compose.material.icons.rounded.PhotoCamera
import androidx.compose.material.icons.rounded.Radar
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.homecore.smarthome.integration.net.platformSupportsLocalHub
import com.homecore.smarthome.media.MediaItem
import com.homecore.smarthome.media.MediaLibrary
import com.homecore.smarthome.media.MediaSaver
import com.homecore.smarthome.media.groupMediaByCamera
import com.homecore.smarthome.model.SmartDevice
import com.homecore.smarthome.model.isCamera
import com.homecore.smarthome.model.onlineCameraCount
import com.homecore.smarthome.presentation.SmartHomeViewModel
import com.homecore.smarthome.ui.camera.CameraFeedView
import com.homecore.smarthome.ui.camera.CameraRecorder
import com.homecore.smarthome.ui.camera.CameraThumbnail
import com.homecore.smarthome.ui.camera.RecordingBadge
import com.homecore.smarthome.ui.camera.captureScope
import com.homecore.smarthome.ui.camera.rememberCameraFeed
import com.homecore.smarthome.ui.camera.savePhoto
import com.homecore.smarthome.ui.camera.toNotice
import com.homecore.smarthome.ui.components.GlassPanel
import com.homecore.smarthome.ui.components.accent
import com.homecore.smarthome.ui.device.DeviceControlPanel
import com.homecore.smarthome.ui.discovery.NewCamerasCard
import com.homecore.smarthome.ui.settings.AddCameraFlow
import com.homecore.smarthome.ui.theme.HomeColors
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.datetime.Instant
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime

/**
 * The Cameras tab: live grid, discovery card, media library. Phones show a camera full-page (with back);
 * wide layouts keep the camera in the side inspector (see App.kt) and this screen stays the grid.
 */
@Composable
fun CamerasScreen(vm: SmartHomeViewModel, arabic: Boolean, expanded: Boolean) {
    val selected by vm.selectedDevice.collectAsState()
    val sel = selected?.takeIf { it.isCamera }
    if (!expanded && sel != null) {
        SystemBackHandler { vm.selectDevice(null) }
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = { vm.selectDevice(null) }) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, if (arabic) "رجوع" else "Back") }
                Text(if (arabic) "الكاميرات" else "Cameras", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            }
            DeviceControlPanel(sel, vm, arabic, pending = false, onClose = null, modifier = Modifier.weight(1f))
        }
        return
    }
    CamerasHome(vm, arabic, expanded, focusedId = sel?.id)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CamerasHome(vm: SmartHomeViewModel, arabic: Boolean, expanded: Boolean, focusedId: String?) {
    val cameras by vm.cameras.collectAsState()
    val scanning by vm.cameraScanning.collectAsState()
    var section by remember { mutableIntStateOf(0) }
    var adding by remember { mutableStateOf(false) }
    if (adding) AddCameraFlow(vm, arabic) { adding = false }

    Column(Modifier.fillMaxSize()) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(if (arabic) "الكاميرات" else "Cameras", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp), itemVerticalAlignment = Alignment.CenterVertically) {
                val online = cameras.onlineCameraCount()
                Row(
                    Modifier.clip(CircleShape).background(HomeColors.Mint.copy(alpha = 0.16f)).padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.size(8.dp).clip(CircleShape).background(if (online > 0) HomeColors.Mint else Color.Gray))
                    Text(
                        if (arabic) "  $online متصلة من ${cameras.size}" else "  $online online of ${cameras.size}",
                        style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold,
                    )
                }
                if (platformSupportsLocalHub) {
                    FilledTonalButton(onClick = vm::scanCamerasNow, enabled = !scanning) {
                        if (scanning) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp) else Icon(Icons.Rounded.Radar, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(if (scanning) (if (arabic) "جارٍ البحث…" else "Scanning…") else if (arabic) "ابحث الآن" else "Scan now")
                    }
                    FilledTonalButton(onClick = { adding = true }) {
                        Icon(Icons.Rounded.Add, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(if (arabic) "إضافة كاميرا" else "Add camera")
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(section == 0, { section = 0 }, label = { Text(if (arabic) "مباشر" else "Live") }, leadingIcon = { Icon(Icons.Rounded.Videocam, null, Modifier.size(16.dp)) })
                FilterChip(section == 1, { section = 1 }, label = { Text(if (arabic) "الوسائط" else "Media") }, leadingIcon = { Icon(Icons.Rounded.Image, null, Modifier.size(16.dp)) })
            }
        }
        if (section == 0) LiveGrid(vm, arabic, cameras, focusedId, Modifier.weight(1f)) else CameraMediaSection(arabic, Modifier.weight(1f))
    }
}

@Composable
private fun LiveGrid(vm: SmartHomeViewModel, arabic: Boolean, cameras: List<SmartDevice>, focusedId: String?, modifier: Modifier) {
    val columns by vm.cameraColumns.collectAsState()
    val found by vm.foundCameras.collectAsState()
    val state = rememberLazyGridState()
    val visibleIds by remember(state) { derivedStateOf { state.layoutInfo.visibleItemsInfo.map { it.key as? String ?: "" } } }
    val live = remember(cameras, visibleIds, focusedId) { planLiveTiles(cameras, visibleIds, focusedId) }

    LazyVerticalGrid(
        columns = GridCells.Fixed(columns),
        state = state,
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 96.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        modifier = modifier.fillMaxSize(),
    ) {
        if (found.isNotEmpty()) item(key = "found", span = { GridItemSpan(maxLineSpan) }) { NewCamerasCard(vm, arabic) }
        item(key = "layout", span = { GridItemSpan(maxLineSpan) }) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(if (arabic) "التخطيط" else "Layout", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                CAMERA_GRID_COLUMNS.forEach { n ->
                    FilterChip(columns == n, { vm.setCameraColumns(n) }, label = { Text("$n") })
                }
            }
        }
        if (cameras.isEmpty()) item(key = "empty", span = { GridItemSpan(maxLineSpan) }) { EmptyCameras(arabic) }
        items(cameras, key = { it.id }) { d ->
            CameraTile(d, live = d.id in live, selected = d.id == focusedId, arabic = arabic, vm = vm, onClick = { vm.selectDevice(d.id) })
        }
    }
}

@Composable
private fun EmptyCameras(arabic: Boolean) {
    GlassPanel(Modifier.fillMaxWidth(), contentPadding = 28.dp) {
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(Icons.Rounded.Videocam, null, Modifier.size(40.dp), tint = HomeColors.Cyan)
            Text(if (arabic) "لا كاميرات بعد" else "No cameras yet", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Text(
                if (arabic) "اضغط «ابحث الآن» أو «إضافة كاميرا» (كاميرا IP أو V720 أو PV)." else "Tap “Scan now” or “Add camera” (IP camera, V720 or PV).",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** One camera: picture (live for V720/MJPEG within the limit, thumbnail otherwise) plus name / status / battery / REC / quick actions. */
@Composable
private fun CameraTile(d: SmartDevice, live: Boolean, selected: Boolean, arabic: Boolean, vm: SmartHomeViewModel, onClick: () -> Unit) {
    GlassPanel(
        Modifier.clip(RoundedCornerShape(24.dp)).clickable(onClick = onClick),
        tint = if (d.isOnline) d.accent() else null, strong = selected, contentPadding = 0.dp,
    ) {
        Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(RoundedCornerShape(24.dp)).background(Color.Black)) {
            if (live) LiveLayer(d, arabic, vm) else CameraThumbnail(d, Modifier.fillMaxSize())
            Row(
                Modifier.align(Alignment.TopStart).padding(8.dp).clip(RoundedCornerShape(12.dp)).background(Color.Black.copy(alpha = 0.55f)).padding(horizontal = 8.dp, vertical = 3.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Box(Modifier.size(8.dp).clip(CircleShape).background(if (d.isOnline) HomeColors.Mint else Color(0xFFE53935)))
                Text(d.displayName(arabic), color = Color.White, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
            }
            d.batteryPercent?.let { b ->
                Row(
                    Modifier.align(Alignment.TopEnd).padding(8.dp).clip(RoundedCornerShape(12.dp)).background(Color.Black.copy(alpha = 0.55f)).padding(horizontal = 6.dp, vertical = 3.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Icon(if (b < 20) Icons.Rounded.BatteryAlert else Icons.Rounded.BatteryFull, null, Modifier.size(14.dp), tint = if (b < 20) Color(0xFFFFB74D) else Color.White)
                    Text("$b%", color = Color.White, style = MaterialTheme.typography.labelSmall)
                }
            }
        }
    }
}

/** Live picture + REC badge + Photo / Record quick buttons for one tile. Owns its own feed, so it only exists while the tile is within the live limit. */
@Composable
private fun BoxScope.LiveLayer(d: SmartDevice, arabic: Boolean, vm: SmartHomeViewModel) {
    val feed = rememberCameraFeed(d, muted = true, maxFps = 8) ?: return
    val recorder = remember(d.id) { CameraRecorder() }
    val scope = rememberCoroutineScope()
    val name = d.displayName(arabic)
    val photoWord = if (arabic) "الصورة" else "Photo"
    val videoWord = if (arabic) "الفيديو" else "Video"
    // A clip still recording when the tile leaves composition (scrolled away, tab switched) is finished and saved.
    DisposableEffect(recorder) {
        onDispose {
            if (recorder.recording) captureScope.launch {
                val r = recorder.stop()
                vm.notify(r.toNotice(arabic, videoWord).text, r.isFailure)
            }
        }
    }
    CameraFeedView(feed, Modifier.fillMaxSize(), ContentScale.Crop)
    RecordingBadge(recorder, arabic, Modifier.align(Alignment.BottomStart).padding(8.dp))
    Row(Modifier.align(Alignment.BottomEnd).padding(6.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        TileButton(Icons.Rounded.PhotoCamera, photoWord, enabled = feed.latestJpeg != null) {
            scope.launch {
                val n = runCatching { savePhoto(feed, name) }.toNotice(arabic, photoWord)
                vm.notify(n.text, n.isError)
            }
        }
        if (feed.canRecord && MediaSaver.supportsRecording) TileButton(
            if (recorder.recording) Icons.Rounded.Stop else Icons.Rounded.FiberManualRecord,
            if (recorder.recording) (if (arabic) "إيقاف" else "Stop") else if (arabic) "تسجيل" else "Record",
            enabled = !recorder.saving, tint = Color(0xFFE53935),
        ) {
            if (recorder.recording) scope.launch {
                val r = captureScope.async { recorder.stop() }.await()
                vm.notify(r.toNotice(arabic, videoWord).text, r.isFailure)
            } else recorder.start(feed, name) { r -> vm.notify(r.toNotice(arabic, videoWord).text, r.isFailure) }
        }
    }
}

@Composable
private fun TileButton(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, enabled: Boolean = true, tint: Color = Color.White, onClick: () -> Unit) {
    Box(
        Modifier.size(34.dp).clip(CircleShape).background(Color.Black.copy(alpha = 0.55f)).clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Icon(icon, label, Modifier.size(18.dp), tint = if (enabled) tint else tint.copy(alpha = 0.4f)) }
}

// ------------------------------------------------------------------ media

@Composable
private fun CameraMediaSection(arabic: Boolean, modifier: Modifier) {
    if (!MediaLibrary.supported) {
        Box(modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
            Text(
                if (arabic) "الصور والفيديو تُحفظ في مجلد التنزيلات في المتصفح." else "In the browser, photos and videos go straight to your downloads folder.",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        return
    }
    var items by remember { mutableStateOf<List<MediaItem>?>(null) }
    var reload by remember { mutableIntStateOf(0) }
    var deleting by remember { mutableStateOf<MediaItem?>(null) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(reload) { items = MediaLibrary.list() }

    deleting?.let { item ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text(if (arabic) "حذف الملف؟" else "Delete this file?") },
            text = { Text(item.name) },
            confirmButton = { TextButton(onClick = { deleting = null; scope.launch { MediaLibrary.delete(item); reload++ } }) { Text(if (arabic) "حذف" else "Delete", color = Color(0xFFE53935)) } },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text(if (arabic) "إلغاء" else "Cancel") } },
        )
    }

    val list = items
    when {
        list == null -> Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        list.isEmpty() -> Box(modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
            Text(
                if (arabic) "لا صور أو فيديو محفوظة بعد. التقط صورة أو سجّل من أي كاميرا." else "No saved photos or videos yet. Take a photo or record from any camera.",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        else -> {
            val groups = remember(list) { groupMediaByCamera(list) }
            androidx.compose.foundation.lazy.LazyColumn(
                modifier.fillMaxSize(), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 96.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                groups.forEach { (camera, files) ->
                    item(key = "h_$camera") {
                        Text(
                            (camera.ifEmpty { if (arabic) "أخرى" else "Other" }) + " · ${files.size}",
                            style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                    }
                    items(files.size, key = { "m_" + files[it].ref }) { i ->
                        MediaRow(files[i], arabic, onDelete = { deleting = files[i] })
                    }
                }
            }
        }
    }
}

@Composable
private fun MediaRow(item: MediaItem, arabic: Boolean, onDelete: () -> Unit) {
    GlassPanel(Modifier.fillMaxWidth(), contentPadding = 10.dp) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(if (item.isVideo) Icons.Rounded.Movie else Icons.Rounded.Image, null, tint = if (item.isVideo) HomeColors.Amber else HomeColors.Cyan)
            Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                Text(formatMediaDate(item.modifiedMs), fontWeight = FontWeight.SemiBold, maxLines = 1)
                Text(
                    "${if (item.isVideo) (if (arabic) "فيديو" else "Video") else (if (arabic) "صورة" else "Photo")} · ${formatSize(item.sizeBytes)} · ${item.name}",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
            if (MediaLibrary.canOpen) IconButton(onClick = { MediaLibrary.open(item) }) { Icon(Icons.Rounded.OpenInNew, if (arabic) "فتح" else "Open") }
            if (MediaLibrary.canDelete) IconButton(onClick = onDelete) { Icon(Icons.Rounded.Delete, if (arabic) "حذف" else "Delete") }
        }
    }
}

/** `2026-01-05 16:36` in the device's time zone. */
internal fun formatMediaDate(epochMillis: Long): String {
    if (epochMillis <= 0) return "—"
    val t = Instant.fromEpochMilliseconds(epochMillis).toLocalDateTime(TimeZone.currentSystemDefault())
    fun p(v: Int) = v.toString().padStart(2, '0')
    return "${t.year}-${p(t.monthNumber)}-${p(t.dayOfMonth)} ${p(t.hour)}:${p(t.minute)}"
}

internal fun formatSize(bytes: Long): String = when {
    bytes >= 1_000_000 -> "${(bytes / 100_000) / 10.0} MB"
    bytes >= 1_000 -> "${bytes / 1_000} KB"
    else -> "$bytes B"
}
