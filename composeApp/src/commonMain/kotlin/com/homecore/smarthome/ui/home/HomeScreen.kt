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

    Box(Modifier.fillMaxSize()) {
        LazyVerticalGrid(
            columns = GridCells.Adaptive(if (expanded) 200.dp else 156.dp),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 96.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.fillMaxSize(),
        ) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                HomeHero(
                    devices = all, arabic = arabic,
                    statusLine = when (val c = connection) {
                        is ConnectionState.Connected -> "${s.homePowered} · ${c.source}"
                        ConnectionState.Connecting -> s.connecting
                        is ConnectionState.Error -> "${s.offline}: ${c.message}"
                        ConnectionState.Disconnected -> s.offline
                    },
                    statusIsError = connection is ConnectionState.Error || connection == ConnectionState.Disconnected,
                )
            }
            item(span = { GridItemSpan(maxLineSpan) }) {
                val energy by vm.energyKwh.collectAsState()
                var open by remember { mutableStateOf(false) }
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        SummaryTile(Icons.Rounded.ToggleOn, s.activeDevices, "$activeCount / ${all.count { it.isControllable }}", HomeColors.Cyan, Modifier.weight(1f))
                        SummaryTile(Icons.Rounded.Bolt, s.power, "${formatOne(totalWatts / 1000)} kW", HomeColors.Amber, Modifier.weight(1f))
                        SummaryTile(
                            Icons.Rounded.EnergySavingsLeaf, if (arabic) "اليوم ▾" else "Energy ▾", formatKwh(energy.values.sum()), HomeColors.Mint,
                            Modifier.weight(1f).clip(RoundedCornerShape(24.dp)).clickable { open = !open },
                        )
                    }
                    AnimatedVisibility(open) {
                        GlassPanel(Modifier.fillMaxWidth()) {
                            EnergyBreakdown(energy, all.associate { it.id to it.displayName(arabic) }, vm.energySince, arabic)
                        }
                    }
                }
            }
            if (cameras.isNotEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
                CamerasChip(cameras.count { it.isOnline }, cameras.size, arabic) { vm.selectTab(com.homecore.smarthome.presentation.AppTab.CAMERAS) }
            }
            if (scenes.isNotEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SectionLabel(s.oneTapScenes)
                    QuickScenes(scenes, arabic) { vm.runScene(it.id) }
                }
            }
            item(span = { GridItemSpan(maxLineSpan) }) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        SectionLabel(s.devices, Modifier.weight(1f))
                        val onHere = visible.filter { it.isOn && it.isControllable }
                        AnimatedVisibility(onHere.size > 1) {
                            RoomOffButton(onHere.size, arabic) { onHere.forEach { vm.togglePower(it) } }
                        }
                    }
                    RoomTabs(all, room, arabic) { vm.selectRoom(it) }
                }
            }
            if (all.isEmpty() && connection !is ConnectionState.Connecting) item(span = { GridItemSpan(maxLineSpan) }) {
                WelcomeCard(vm, arabic)
            } else if (visible.isEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
                GlassPanel(Modifier.fillMaxWidth(), contentPadding = 28.dp) {
                    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("🏠", style = MaterialTheme.typography.displaySmall)
                        Text(if (arabic) "لا أجهزة هنا بعد" else "Nothing in this room yet", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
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
private fun SectionLabel(text: String, modifier: Modifier = Modifier) {
    Text(
        text.uppercase(), modifier = modifier, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold,
        color = MaterialTheme.colorScheme.onSurfaceVariant, letterSpacing = 1.2.sp,
    )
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
                androidx.compose.material3.Button(onClick = { vm.selectTab(com.homecore.smarthome.presentation.AppTab.DEVICES) }, modifier = Modifier.fillMaxWidth()) {
                    Text(if (arabic) "🔍  ابحث عن أجهزة في شبكتي" else "🔍  Find devices on my network")
                }
                androidx.compose.material3.FilledTonalButton(onClick = { vm.openSettingsPage("integrations") }, modifier = Modifier.fillMaxWidth()) {
                    Text(if (arabic) "➕  أضف تكاملاً (MQTT، Shelly، Tasmota، ESPHome)" else "➕  Add an integration (MQTT, Shelly, Tasmota, ESPHome)")
                }
            } else {
                androidx.compose.material3.Button(onClick = { vm.selectTab(com.homecore.smarthome.presentation.AppTab.SETTINGS) }, modifier = Modifier.fillMaxWidth()) {
                    Text(if (arabic) "🏠  اتصل بـ Home Assistant" else "🏠  Connect to Home Assistant")
                }
            }
            androidx.compose.material3.TextButton(onClick = { vm.setMockMode(true) }, modifier = Modifier.fillMaxWidth()) {
                Text(if (arabic) "جرّب العرض التوضيحي بأجهزة وهمية" else "Try the demo with simulated devices")
            }
        }
    }
}

/** Compact shortcut to the Cameras tab ("Cameras: 3 online"). */
@Composable
private fun CamerasChip(online: Int, total: Int, arabic: Boolean, onClick: () -> Unit) {
    GlassPanel(Modifier.fillMaxWidth().clip(RoundedCornerShape(24.dp)).clickable(onClick = onClick), contentPadding = 12.dp) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Box(Modifier.size(30.dp).clip(CircleShape).background(HomeColors.Cyan.copy(alpha = 0.18f)), contentAlignment = Alignment.Center) {
                Icon(Icons.Rounded.Videocam, null, tint = HomeColors.Cyan, modifier = Modifier.size(18.dp))
            }
            Text(
                if (arabic) "الكاميرات: $online متصلة من $total" else "Cameras: $online online of $total",
                Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold,
            )
            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
