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
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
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
import androidx.compose.ui.unit.sp
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.material.icons.rounded.EnergySavingsLeaf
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
import com.homecore.smarthome.ui.theme.Lucide
import com.homecore.smarthome.ui.theme.mono
import com.homecore.smarthome.ui.components.IconTile
import com.homecore.smarthome.ui.components.SectionCaption
import com.homecore.smarthome.ui.components.LogbookList

@Composable
fun HomeScreen(vm: SmartHomeViewModel, arabic: Boolean, expanded: Boolean, voiceSupported: Boolean) {
    val s = LocalStrings.current
    val all by vm.smartDevices.collectAsState()
    val cameras by vm.cameras.collectAsState()
    val visible by vm.visibleDevices.collectAsState()
    val room by vm.room.collectAsState()
    val selected by vm.selectedDevice.collectAsState()
    val pending by vm.pendingDevices.collectAsState()
    val connection by vm.connection.collectAsState()
    val scenes by vm.scenes.collectAsState()

    val activeCount = all.count { it.isOn && it.isControllable }
    val totalWatts = all.sumOf { it.powerWatts ?: 0.0 } + all.count { it.type.name == "LIGHT" && it.isOn } * 9.0 +
        all.count { it.type.name == "AC" && it.isOn } * 1200.0

    val energy by vm.energyKwh.collectAsState()
    val logbook by vm.logbook.collectAsState()
    val pad = if (expanded) 32.dp else 20.dp
    LazyVerticalGrid(
        columns = GridCells.Adaptive(if (expanded) 220.dp else 200.dp),
        contentPadding = PaddingValues(start = pad, end = pad, top = pad, bottom = 40.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
        modifier = Modifier.fillMaxSize(),
    ) {
        item(span = { GridItemSpan(maxLineSpan) }) {
            HomeHero(
                devices = all, arabic = arabic, expanded = expanded,
                statusLine = when (val c = connection) {
                    is ConnectionState.Connected -> "${s.homePowered} · ${c.source}"
                    ConnectionState.Connecting -> s.connecting
                    is ConnectionState.Error -> "${s.offline}: ${c.message}"
                    ConnectionState.AuthFailed -> s.offline
                    ConnectionState.Disconnected -> s.offline
                },
                statusIsError = connection is ConnectionState.Error || connection == ConnectionState.Disconnected || connection == ConnectionState.AuthFailed,
            )
        }
        item(span = { GridItemSpan(maxLineSpan) }) {
            var open by remember { mutableStateOf(false) }
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    SummaryTile(Lucide.ToggleRight, s.activeDevices, "$activeCount / ${all.count { it.isControllable }}", HomeColors.Cyan, Modifier.weight(1f))
                    SummaryTile(Lucide.Bolt, s.power, "${formatTwo(totalWatts / 1000)} kW", HomeColors.Amber, Modifier.weight(1f))
                    SummaryTile(
                        Lucide.Leaf, (if (arabic) "اليوم" else "Energy") + if (open) " ▴" else " ▾", formatKwh(energy.values.sum()), HomeColors.Mint,
                        Modifier.weight(1f).clip(RoundedCornerShape(16.dp)).clickable { open = !open },
                    )
                }
                AnimatedVisibility(open) {
                    GlassPanel(Modifier.fillMaxWidth(), contentPadding = 20.dp) {
                        EnergyBreakdown(energy, all.associate { it.id to it.displayName(arabic) }, vm.energySince, arabic)
                    }
                }
            }
        }
        if (cameras.isNotEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
            CamerasChip(cameras.count { it.isOnline }, cameras.size, arabic) { vm.selectTab(com.homecore.smarthome.presentation.AppTab.CAMERAS) }
        }
        if (scenes.isNotEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SectionCaption(if (arabic) s.oneTapScenes else "Quick Scenes")
                QuickScenes(scenes, arabic) { vm.runScene(it.id) }
            }
        }
        item(span = { GridItemSpan(maxLineSpan) }) {
            androidx.compose.foundation.layout.FlowRow(
                Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                verticalArrangement = Arrangement.spacedBy(12.dp), itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                RoomTabs(all, room, arabic) { vm.selectRoom(it) }
                val onHere = visible.filter { it.isOn && it.isControllable }
                AnimatedVisibility(onHere.size > 1) {
                    RoomOffButton(onHere.size, arabic) { onHere.forEach { vm.togglePower(it) } }
                }
            }
        }
        if (all.isEmpty() && connection !is ConnectionState.Connecting) item(span = { GridItemSpan(maxLineSpan) }) {
            WelcomeCard(vm, arabic)
        } else if (visible.isEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
            GlassPanel(Modifier.fillMaxWidth(), contentPadding = 40.dp) {
                Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    IconTile(Lucide.House, HomeColors.Cyan)
                    Text(if (arabic) "لا أجهزة هنا بعد" else "Nothing in this room yet", style = MaterialTheme.typography.titleMedium)
                    Text(
                        if (arabic) "أضف جهازاً من تبويب الأجهزة" else "Add one from the Devices tab — it takes seconds",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        items(visible, key = { it.id }) { d ->
            DeviceCard(
                device = d, arabic = arabic, selected = selected?.id == d.id, pending = d.id in pending,
                onClick = { vm.selectDevice(d.id) }, onToggle = { vm.togglePower(d) },
                onBrightness = { vm.setBrightness(d, it) },
                energyKwh = energy[d.id],
                modifier = Modifier.animateItem(),
            )
        }
        if (logbook.isNotEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
            GlassPanel(Modifier.fillMaxWidth(), contentPadding = 20.dp) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(if (arabic) "سجل الأحداث" else "Logbook", style = MaterialTheme.typography.titleSmall)
                    LogbookList(logbook, arabic, max = 14)
                }
            }
        }
    }
}

private fun formatTwo(v: Double): String {
    val r = kotlin.math.round(v * 100).toLong()
    return "${r / 100}.${(r % 100).toString().padStart(2, '0')}"
}

@Composable
private fun SummaryTile(icon: ImageVector, label: String, value: String, color: Color, modifier: Modifier) {
    GlassPanel(modifier.animateContentSize(), contentPadding = 16.dp) {
        Column {
            IconTile(icon, color, size = 32.dp, iconSize = 16.dp, radius = 8.dp)
            Spacer(Modifier.size(10.dp))
            Text("\u2066$value\u2069", fontFamily = mono, fontSize = 18.sp, fontWeight = FontWeight.Bold, maxLines = 1, color = MaterialTheme.colorScheme.onSurface)
            Text(label, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Normal, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
        }
    }
}



/** First run (or a hub with no devices yet): three clear ways forward instead of an empty grid. */
@Composable
private fun WelcomeCard(vm: SmartHomeViewModel, arabic: Boolean) {
    val localHub = com.homecore.smarthome.integration.net.platformSupportsLocalHub
    GlassPanel(Modifier.fillMaxWidth(), tint = HomeColors.Cyan, contentPadding = 24.dp) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(if (arabic) "مرحباً بك في HomeCore 👋" else "Welcome to HomeCore 👋", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            Text(
                if (arabic) "لا توجد أجهزة متصلة بعد. اختر طريقة للبدء:" else "No devices connected yet. Pick how you want to start:",
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (localHub) {
                com.homecore.smarthome.ui.components.Button(onClick = { vm.selectTab(com.homecore.smarthome.presentation.AppTab.DEVICES) }, modifier = Modifier.fillMaxWidth()) {
                    Text(if (arabic) "🔍  ابحث عن أجهزة في شبكتي" else "🔍  Find devices on my network")
                }
                com.homecore.smarthome.ui.components.FilledTonalButton(onClick = { vm.openSettingsPage("integrations") }, modifier = Modifier.fillMaxWidth()) {
                    Text(if (arabic) "➕  أضف تكاملاً (MQTT، Shelly، Tasmota، ESPHome)" else "➕  Add an integration (MQTT, Shelly, Tasmota, ESPHome)")
                }
            } else {
                com.homecore.smarthome.ui.components.Button(onClick = { vm.selectTab(com.homecore.smarthome.presentation.AppTab.SETTINGS) }, modifier = Modifier.fillMaxWidth()) {
                    Text(if (arabic) "🏠  اتصل بـ Home Assistant" else "🏠  Connect to Home Assistant")
                }
            }
            com.homecore.smarthome.ui.components.TextButton(onClick = { vm.setMockMode(true) }, modifier = Modifier.fillMaxWidth()) {
                Text(if (arabic) "جرّب العرض التوضيحي بأجهزة وهمية" else "Try the demo with simulated devices")
            }
        }
    }
}

/** Compact shortcut to the Cameras tab ("Cameras: 3 online"). */
@Composable
private fun CamerasChip(online: Int, total: Int, arabic: Boolean, onClick: () -> Unit) {
    GlassPanel(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).clickable(onClick = onClick), contentPadding = 0.dp) {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            IconTile(Lucide.Video, HomeColors.Cyan, size = 32.dp, iconSize = 16.dp, radius = 8.dp)
            Text(
                if (arabic) "الكاميرات: $online متصلة من $total" else "Cameras: $online online of $total",
                Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold,
            )
            Icon(Lucide.ChevronRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(16.dp))
        }
    }
}
