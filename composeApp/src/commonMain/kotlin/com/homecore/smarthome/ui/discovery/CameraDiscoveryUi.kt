package com.homecore.smarthome.ui.discovery

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Videocam
import com.homecore.smarthome.ui.components.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import com.homecore.smarthome.ui.components.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.homecore.smarthome.di.AppContainer
import com.homecore.smarthome.discovery.FoundCamera
import com.homecore.smarthome.integration.net.platformSupportsLocalHub
import com.homecore.smarthome.presentation.SmartHomeViewModel
import com.homecore.smarthome.ui.components.GlassPanel
import com.homecore.smarthome.ui.theme.HomeColors
import kotlinx.datetime.Instant
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime

/** Starts the automatic camera scan and keeps it in step with the app being in the foreground. Renders nothing. */
@Composable
fun CameraDiscoveryEffects(container: AppContainer) {
    if (!platformSupportsLocalHub) return
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(container) { container.cameraScanner.start(); container.networkDeviceScanner.start() }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, _ -> lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED).let { fg -> container.cameraScanner.setForeground(fg); container.networkDeviceScanner.setForeground(fg) } }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer); container.cameraScanner.setForeground(false); container.networkDeviceScanner.setForeground(false) }
    }
    val settings by container.cameraDiscoveryStore.settings.collectAsState()
    LaunchedEffect(settings.autoScan, settings.notifications) {
        if (settings.autoScan && settings.notifications) container.systemNotifier.requestPermission()
    }
}

/** "New cameras found" card for the top of Home. Draws nothing when there is nothing new. */
@Composable
fun NewCamerasCard(vm: SmartHomeViewModel, arabic: Boolean) {
    val found by vm.foundCameras.collectAsState()
    val adding by vm.addingCamera.collectAsState()
    if (found.isEmpty()) return
    GlassPanel(Modifier.fillMaxWidth(), contentPadding = 20.dp) {
        Column {
            Text(
                (if (arabic) "تم العثور على كاميرات جديدة" else "New cameras found on network") + " (${found.size})",
                style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(bottom = 8.dp),
            )
            found.forEachIndexed { i, cam ->
                if (i > 0) com.homecore.smarthome.ui.components.HairlineDivider()
                FoundCameraRow(cam, adding == cam.id, adding != null, arabic, { vm.addFoundCamera(cam) }, { vm.dismissFoundCamera(cam.id) })
            }
        }
    }
}

@Composable
private fun FoundCameraRow(cam: FoundCamera, busy: Boolean, anyBusy: Boolean, arabic: Boolean, onAdd: () -> Unit, onDismiss: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(cam.label, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(cam.detail, fontFamily = com.homecore.smarthome.ui.theme.mono, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        com.homecore.smarthome.ui.components.PillButton(if (arabic) "تجاهل" else "Dismiss", onClick = onDismiss, enabled = !anyBusy, style = com.homecore.smarthome.ui.components.PillStyle.Ghost)
        Spacer(Modifier.width(8.dp))
        com.homecore.smarthome.ui.components.PillButton(if (busy) "…" else if (arabic) "إضافة" else "Add", onClick = onAdd, enabled = !anyBusy, icon = com.homecore.smarthome.ui.theme.Lucide.Check)
    }
}

/** `HH:mm` in the device's time zone. */
fun formatClock(epochMillis: Long): String {
    val t = Instant.fromEpochMilliseconds(epochMillis).toLocalDateTime(TimeZone.currentSystemDefault())
    return "${t.hour.toString().padStart(2, '0')}:${t.minute.toString().padStart(2, '0')}"
}

/** "New devices found" (Hue bridge, Cast, Sonos) for Home and the integrations screen. Draws nothing when there is nothing new. */
@Composable
fun NewNetworkDevicesCard(vm: SmartHomeViewModel, arabic: Boolean) {
    val found by vm.foundNetworkDevices.collectAsState()
    val adding by vm.addingNetworkDevice.collectAsState()
    if (found.isEmpty()) return
    GlassPanel(Modifier.fillMaxWidth(), contentPadding = 20.dp) {
        Column {
            Text(
                (if (arabic) "تم العثور على أجهزة جديدة" else "New devices found on network") + " (${found.size})",
                style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(bottom = 8.dp),
            )
            found.forEachIndexed { i, d ->
                if (i > 0) com.homecore.smarthome.ui.components.HairlineDivider()
                Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(d.label, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(d.detail, fontFamily = com.homecore.smarthome.ui.theme.mono, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    com.homecore.smarthome.ui.components.PillButton(if (arabic) "تجاهل" else "Dismiss", onClick = { vm.dismissFoundNetworkDevice(d.id) }, enabled = adding == null, style = com.homecore.smarthome.ui.components.PillStyle.Ghost)
                    Spacer(Modifier.width(8.dp))
                    com.homecore.smarthome.ui.components.PillButton(
                        if (adding == d.id) "…" else if (arabic) "إضافة" else if (d.kind == com.homecore.smarthome.model.IntegrationKind.HUE) "Pair" else "Add",
                        onClick = { vm.addFoundNetworkDevice(d) }, enabled = adding == null, icon = com.homecore.smarthome.ui.theme.Lucide.Check,
                    )
                }
            }
            if (found.any { it.kind == com.homecore.smarthome.model.IntegrationKind.HUE }) Text(
                if (arabic) "لإقران Hue اضغط زر الربط على الجسر ثم اضغط إقران." else "To pair a Hue bridge, press its link button first, then tap Pair.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
