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
import com.homecore.smarthome.ui.components.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import com.homecore.smarthome.ui.components.OutlinedButton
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
import com.homecore.smarthome.ui.components.HairlineDivider
import com.homecore.smarthome.ui.components.IconTile
import com.homecore.smarthome.ui.components.PageHeader
import com.homecore.smarthome.ui.components.PillButton
import com.homecore.smarthome.ui.components.PillStyle
import com.homecore.smarthome.ui.components.color
import com.homecore.smarthome.ui.components.formatOne
import com.homecore.smarthome.ui.components.label
import com.homecore.smarthome.ui.theme.HomeColors
import com.homecore.smarthome.ui.theme.LocalGlass
import com.homecore.smarthome.ui.theme.Lucide
import com.homecore.smarthome.ui.theme.mono
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.sp

@Composable
fun DiscoveryScreen(vm: SmartHomeViewModel, arabic: Boolean) {
    val s = LocalStrings.current
    val state by vm.discovery.collectAsState()
    val devices by vm.smartDevices.collectAsState()
    val logbook by vm.logbook.collectAsState()
    var protocols by remember { mutableStateOf(setOf(Protocol.WIFI, Protocol.MQTT, Protocol.LAN, Protocol.MATTER)) }

    BoxWithConstraints(Modifier.fillMaxSize()) {
    val expanded = maxWidth >= 600.dp
    val pad = if (expanded) 32.dp else 20.dp
    LazyVerticalGrid(
        columns = GridCells.Adaptive(260.dp),
        contentPadding = PaddingValues(start = pad, end = pad, top = pad, bottom = 40.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
        modifier = Modifier.fillMaxSize(),
    ) {
        item(span = { GridItemSpan(maxLineSpan) }) {
            Column(verticalArrangement = Arrangement.spacedBy(20.dp)) {
                PageHeader(
                    if (arabic) s.discovery else "Device Discovery",
                    if (arabic) s.discoveryHint else "Scan local LAN, MQTT topics, Shelly, Tasmota, ESPHome, and ONVIF cameras.",
                ) {
                    if (state.scanning) {
                        Radar(true, Modifier.size(36.dp))
                        PillButton(s.stop, onClick = vm::stopScan, icon = Lucide.Square, style = PillStyle.Outline, large = true)
                    } else PillButton(if (arabic) s.scan else "Scan Network", onClick = vm::startScan, icon = Lucide.Radar, style = PillStyle.Amber, large = true)
                }
                Row(
                    Modifier.clip(RoundedCornerShape(12.dp)).background(LocalGlass.current.well).padding(4.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    val all = protocols.size == Protocol.entries.size
                    ProtocolSegment(if (arabic) "كل البروتوكولات" else "All Protocols", all) { protocols = Protocol.entries.toSet() }
                    Protocol.entries.forEach { p ->
                        ProtocolSegment(p.label(), !all && p in protocols) {
                            protocols = when {
                                all -> setOf(p)
                                p in protocols -> (protocols - p).ifEmpty { Protocol.entries.toSet() }
                                else -> protocols + p
                            }
                        }
                    }
                }
                if (state.scanning) Text(s.scanning, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
            }
        }
        items(state.found.filter { it.protocol in protocols }, key = { it.id }) { d ->
            FoundCard(d, arabic, pairing = state.pairing == d.id, paired = d.id in state.paired, onPair = { room -> vm.pair(d, room) })
        }
        item(span = { GridItemSpan(maxLineSpan) }) {
            Text(
                (if (arabic) s.myDevices else "Paired Hardware") + " (${devices.size})", style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.padding(top = 16.dp),
            )
        }
        if (devices.isNotEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
            PairedTable(devices, arabic, wide = expanded)
        }
        item(key = "logbook", span = { GridItemSpan(maxLineSpan) }) {
            GlassPanel(Modifier.fillMaxWidth(), contentPadding = 20.dp) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(if (arabic) "سجل الأحداث" else "Logbook", style = MaterialTheme.typography.titleSmall)
                    LogbookList(logbook, arabic, max = 60)
                }
            }
        }
    }
    }
}

@Composable
private fun ProtocolSegment(text: String, selected: Boolean, onClick: () -> Unit) {
    val glass = LocalGlass.current
    Text(
        text,
        Modifier.clip(RoundedCornerShape(8.dp)).background(if (selected) glass.wellSelected else Color.Transparent)
            .clickable(onClick = onClick).padding(horizontal = 14.dp, vertical = 7.dp),
        style = MaterialTheme.typography.labelMedium,
        color = if (selected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/** Paired hardware as a hairline table: Device · Protocol · IP · Firmware · State. */
@Composable
private fun PairedTable(devices: List<com.homecore.smarthome.model.SmartDevice>, arabic: Boolean, wide: Boolean) {
    val s = LocalStrings.current
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    GlassPanel(Modifier.fillMaxWidth(), contentPadding = 0.dp) {
        Column {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
                Text(if (arabic) "الجهاز" else "Device", Modifier.weight(2.2f), style = MaterialTheme.typography.labelMedium, color = muted)
                if (wide) Text(if (arabic) "البروتوكول" else "Protocol", Modifier.weight(1f), style = MaterialTheme.typography.labelMedium, color = muted)
                Text(if (arabic) "عنوان IP" else "IP Address", Modifier.weight(1.4f), style = MaterialTheme.typography.labelMedium, color = muted)
                if (wide) Text(if (arabic) "البرنامج الثابت" else "Firmware", Modifier.weight(1.2f), style = MaterialTheme.typography.labelMedium, color = muted)
                Text(if (arabic) "الحالة" else "State", Modifier.weight(0.8f), style = MaterialTheme.typography.labelMedium, color = muted, textAlign = TextAlign.End)
            }
            devices.forEach { d ->
                HairlineDivider()
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 11.dp), verticalAlignment = Alignment.CenterVertically) {
                    Row(Modifier.weight(2.2f), verticalAlignment = Alignment.CenterVertically) {
                        Icon(d.type.icon(), null, Modifier.size(14.dp), tint = d.type.color())
                        Column(Modifier.padding(horizontal = 10.dp)) {
                            Text(d.displayName(arabic), style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(d.areaName ?: if (arabic) d.room.labelAr else d.room.labelEn, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Normal, color = muted, maxLines = 1)
                        }
                    }
                    if (wide) Text(d.protocol.label(), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                    Text(d.ipAddress.ifBlank { "—" }, Modifier.weight(1.4f), fontFamily = mono, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (wide) Text(d.firmwareVersion ?: "—", Modifier.weight(1.2f), fontFamily = mono, fontSize = 12.sp, color = muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        when {
                            !d.isOnline -> s.offline
                            d.type == com.homecore.smarthome.model.DeviceType.SENSOR -> d.temperatureC?.let { "${formatOne(it)}°C" } ?: d.humidityPercent?.let { "$it%" } ?: "—"
                            d.type == com.homecore.smarthome.model.DeviceType.CAMERA -> s.online
                            d.isOn -> s.on
                            else -> s.off
                        },
                        Modifier.weight(0.8f), style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.End,
                        color = if (!d.isOnline) HomeColors.Coral else MaterialTheme.colorScheme.onSurface, maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
private fun FoundCard(d: DiscoveredDevice, arabic: Boolean, pairing: Boolean, paired: Boolean, onPair: (RoomId) -> Unit) {
    val s = LocalStrings.current
    var menu by remember { mutableStateOf(false) }
    GlassPanel(Modifier.fillMaxWidth(), contentPadding = 20.dp) {
        Column {
            Row(verticalAlignment = Alignment.Top) {
                IconTile(d.type.icon(), d.type.color(), active = false)
                Spacer(Modifier.weight(1f))
                Icon(Lucide.Wifi, null, Modifier.size(13.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(" ${d.signalDbm} dBm", fontFamily = mono, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Text(d.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 14.dp))
            Text(
                "${d.protocol.label()} · ${d.address}", fontFamily = mono, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 4.dp, bottom = 18.dp),
            )
            when {
                paired -> Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                    Icon(Lucide.Check, null, Modifier.size(16.dp), tint = HomeColors.Mint); Text(" ${s.paired}", color = HomeColors.Mint, style = MaterialTheme.typography.labelLarge)
                }
                pairing -> Box(Modifier.fillMaxWidth().padding(vertical = 6.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp) }
                else -> Box {
                    PillButton(if (arabic) s.pair else "Pair Device", onClick = { menu = true }, icon = Lucide.Plus, style = PillStyle.Light, modifier = Modifier.fillMaxWidth())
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
