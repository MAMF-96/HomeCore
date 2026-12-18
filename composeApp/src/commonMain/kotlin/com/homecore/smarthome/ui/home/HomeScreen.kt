package com.homecore.smarthome.ui.home

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.ToggleOn
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.homecore.smarthome.model.ConnectionState
import com.homecore.smarthome.model.RoomId
import com.homecore.smarthome.presentation.SmartHomeViewModel
import com.homecore.smarthome.ui.components.DeviceCard
import com.homecore.smarthome.ui.components.GlassPanel
import com.homecore.smarthome.ui.components.formatOne
import com.homecore.smarthome.ui.components.EnergyBreakdown
import com.homecore.smarthome.ui.components.formatKwh
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.homecore.smarthome.ui.strings.LocalStrings
import com.homecore.smarthome.ui.theme.HomeColors

@Composable
fun HomeScreen(vm: SmartHomeViewModel, arabic: Boolean, expanded: Boolean, voiceSupported: Boolean) {
    val s = LocalStrings.current
    val all by vm.devices.collectAsState()
    val visible by vm.visibleDevices.collectAsState()
    val room by vm.room.collectAsState()
    val selected by vm.selectedDevice.collectAsState()
    val pending by vm.pendingDevices.collectAsState()
    val connection by vm.connection.collectAsState()

    val activeCount = all.count { it.isOn && it.isControllable }
    val totalWatts = all.sumOf { it.powerWatts ?: 0.0 } + all.count { it.type.name == "LIGHT" && it.isOn } * 9.0 +
        all.count { it.type.name == "AC" && it.isOn } * 1200.0

    Box(Modifier.fillMaxSize()) {
        LazyVerticalGrid(
            columns = GridCells.Adaptive(if (expanded) 200.dp else 156.dp),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 96.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.fillMaxSize(),
        ) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(s.appName, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
                        Text(
                            when (val c = connection) {
                                is ConnectionState.Connected -> "${s.homePowered} · ${c.source}"
                                ConnectionState.Connecting -> s.connecting
                                is ConnectionState.Error -> "${s.offline}: ${c.message}"
                                ConnectionState.Disconnected -> s.offline
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = if (connection is ConnectionState.Error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                        )
                    }
                    IconButton(onClick = { vm.refresh() }) { Icon(Icons.Rounded.Refresh, null) }
                }
            }
            item(span = { GridItemSpan(maxLineSpan) }) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    SummaryTile(Icons.Rounded.ToggleOn, s.activeDevices, "$activeCount / ${all.count { it.isControllable }}", HomeColors.Cyan, Modifier.weight(1f))
                    SummaryTile(Icons.Rounded.Bolt, s.power, "${formatOne(totalWatts / 1000)} kW", HomeColors.Amber, Modifier.weight(1f))
                    SummaryTile(
                        if (connection is ConnectionState.Connected) Icons.Rounded.Cloud else Icons.Rounded.CloudOff,
                        s.homePowered.substringBefore(' '),
                        if (connection is ConnectionState.Connected) s.online else s.offline,
                        if (connection is ConnectionState.Connected) HomeColors.Mint else HomeColors.Coral,
                        Modifier.weight(1f),
                    )
                }
            }
            item(span = { GridItemSpan(maxLineSpan) }) {
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    RoomId.entries.filter { r -> r != RoomId.OTHER || all.any { it.room == RoomId.OTHER } }.forEach { r ->
                        FilterChip(
                            selected = room == r,
                            onClick = { vm.selectRoom(r) },
                            label = { Text(if (arabic) r.labelAr else r.labelEn) },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.2f),
                                selectedLabelColor = MaterialTheme.colorScheme.primary,
                            ),
                        )
                    }
                }
            }
            item(span = { GridItemSpan(maxLineSpan) }) {
                val energy by vm.energyKwh.collectAsState()
                var open by remember { mutableStateOf(false) }
                GlassPanel(Modifier.fillMaxWidth().clip(RoundedCornerShape(24.dp)).clickable { open = !open }) {
                    Column {
                        Text(if (arabic) "⚡ الطاقة" else "⚡ Energy", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                        if (open) EnergyBreakdown(energy, all.associate { it.id to it.displayName(arabic) }, vm.energySince, arabic)
                        else Text(
                            formatKwh(energy.values.sum()) + if (arabic) " · اضغط للتفاصيل" else " used · tap for breakdown",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            items(visible, key = { it.id }) { d ->
                DeviceCard(
                    device = d, arabic = arabic, selected = selected?.id == d.id, pending = d.id in pending,
                    onClick = { vm.selectDevice(d.id) }, onToggle = { vm.togglePower(d) },
                    modifier = Modifier.animateItem(),
                )
            }
        }

        FloatingActionButton(
            onClick = { vm.openPalette(); if (voiceSupported) vm.startListening() },
            containerColor = MaterialTheme.colorScheme.primary,
            modifier = Modifier.align(Alignment.BottomEnd).padding(20.dp),
        ) { Icon(if (voiceSupported) Icons.Rounded.Mic else Icons.Rounded.Keyboard, s.commandTitle) }
    }
}

@Composable
private fun SummaryTile(icon: ImageVector, label: String, value: String, color: Color, modifier: Modifier) {
    GlassPanel(modifier.animateContentSize(), contentPadding = 12.dp) {
        Column {
            Box(Modifier.size(30.dp).clip(CircleShape).background(color.copy(alpha = 0.18f)), contentAlignment = Alignment.Center) {
                Icon(icon, null, tint = color, modifier = Modifier.size(18.dp))
            }
            Spacer(Modifier.size(8.dp))
            Text(value, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, maxLines = 1)
            Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
        }
    }
}

