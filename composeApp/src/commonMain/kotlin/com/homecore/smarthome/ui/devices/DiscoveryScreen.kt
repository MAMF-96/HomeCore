package com.homecore.smarthome.ui.devices

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Radar
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.homecore.smarthome.model.DiscoveredDevice
import com.homecore.smarthome.model.Protocol
import com.homecore.smarthome.model.RoomId
import com.homecore.smarthome.presentation.SmartHomeViewModel
import com.homecore.smarthome.ui.components.GlassPanel
import com.homecore.smarthome.ui.components.LogbookList
import com.homecore.smarthome.ui.components.icon
import com.homecore.smarthome.ui.strings.LocalStrings

@Composable
fun DiscoveryScreen(vm: SmartHomeViewModel, arabic: Boolean) {
    val s = LocalStrings.current
    val state by vm.discovery.collectAsState()
    val devices by vm.smartDevices.collectAsState()
    val logbook by vm.logbook.collectAsState()
    var protocols by remember { mutableStateOf(setOf(Protocol.WIFI, Protocol.MQTT, Protocol.LAN, Protocol.MATTER)) }

    LazyColumn(
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        modifier = Modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        item {
            GlassPanel(Modifier.fillMaxWidth().widthIn(max = 720.dp), strong = true) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
                    Text(s.discovery, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                    Text(s.discoveryHint, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Radar(state.scanning, Modifier.size(180.dp).padding(16.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Protocol.entries.forEach { p ->
                            FilterChip(
                                selected = p in protocols,
                                onClick = { protocols = if (p in protocols) protocols - p else protocols + p },
                                label = { Text(p.name.replace("WIFI", "Wi-Fi")) },
                            )
                        }
                    }
                    if (state.scanning) {
                        Text(s.scanning, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(vertical = 8.dp))
                        OutlinedButton(onClick = vm::stopScan) { Icon(Icons.Rounded.Stop, null); Text(" ${s.stop}") }
                    } else {
                        Button(onClick = vm::startScan, modifier = Modifier.padding(top = 8.dp)) { Icon(Icons.Rounded.Radar, null); Text(" ${s.scan}") }
                    }
                }
            }
        }
        items(state.found.filter { it.protocol in protocols }, key = { it.id }) { d ->
            FoundRow(d, arabic, pairing = state.pairing == d.id, paired = d.id in state.paired, onPair = { room -> vm.pair(d, room) })
        }
        item {
            Text(
                "${s.myDevices} (${devices.size})", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold,
                modifier = Modifier.fillMaxWidth().widthIn(max = 720.dp).padding(top = 12.dp),
            )
        }
        RoomId.entries.filter { it != RoomId.ALL }.forEach { room ->
            val inRoom = devices.filter { it.room == room }
            if (inRoom.isNotEmpty()) item(key = "room_${room.name}") {
                GlassPanel(Modifier.fillMaxWidth().widthIn(max = 720.dp)) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(if (arabic) room.labelAr else room.labelEn, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                        inRoom.forEach { d ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(d.type.icon(), null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                Text(" ${d.displayName(arabic)}", Modifier.weight(1f))
                                Text("${d.protocol.name} · ${d.ipAddress}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
        }
        item(key = "logbook") {
            GlassPanel(Modifier.fillMaxWidth().widthIn(max = 720.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(if (arabic) "سجل الأحداث" else "Logbook", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    LogbookList(logbook, arabic, max = 60)
                }
            }
        }
    }
}

@Composable
private fun FoundRow(d: DiscoveredDevice, arabic: Boolean, pairing: Boolean, paired: Boolean, onPair: (RoomId) -> Unit) {
    val s = LocalStrings.current
    var menu by remember { mutableStateOf(false) }
    GlassPanel(Modifier.fillMaxWidth().widthIn(max = 720.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(d.type.icon(), null, tint = MaterialTheme.colorScheme.primary)
            Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                Text(d.name, fontWeight = FontWeight.SemiBold)
                Text("${d.protocol.name} · ${d.address} · ${d.signalDbm} dBm", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            when {
                paired -> Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Rounded.CheckCircle, null, tint = MaterialTheme.colorScheme.primary); Text(" ${s.paired}")
                }
                pairing -> CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                else -> Box {
                    Button(onClick = { menu = true }) { Text(s.pair) }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        Text(s.addToRoom, style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp))
                        RoomId.entries.filter { it != RoomId.ALL }.forEach { r ->
                            DropdownMenuItem(text = { Text(if (arabic) r.labelAr else r.labelEn) }, onClick = { menu = false; onPair(r) })
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Radar(active: Boolean, modifier: Modifier) {
    val color = MaterialTheme.colorScheme.primary
    val t by rememberInfiniteTransition().animateFloat(0f, 1f, infiniteRepeatable(tween(1800, easing = LinearEasing), RepeatMode.Restart))
    Canvas(modifier) {
        val r = size.minDimension / 2
        listOf(0.33f, 0.66f, 1f).forEach { drawCircle(color.copy(alpha = 0.15f), r * it, style = Stroke(1.dp.toPx())) }
        if (active) {
            listOf(0f, 0.5f).forEach { offset ->
                val p = (t + offset) % 1f
                drawCircle(color.copy(alpha = (1f - p) * 0.6f), r * p, style = Stroke(3.dp.toPx()))
            }
        }
        drawCircle(color, 6.dp.toPx())
    }
}
