package com.homecore.smarthome.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.NetworkPing
import androidx.compose.material3.AssistChip
import com.homecore.smarthome.ui.components.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import com.homecore.smarthome.ui.components.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.homecore.smarthome.debug.DebugLogEntry
import com.homecore.smarthome.debug.LogDirection
import com.homecore.smarthome.presentation.SmartHomeViewModel
import com.homecore.smarthome.ui.strings.LocalStrings
import com.homecore.smarthome.ui.theme.HomeColors
import com.homecore.smarthome.voice.AssistantKind
import kotlin.math.roundToLong

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DeveloperModeSection(vm: SmartHomeViewModel) {
    val s = LocalStrings.current
    val mock by vm.isMockMode.collectAsState()
    val latency by vm.latencyMs.collectAsState()
    val errors by vm.simulateErrors.collectAsState()
    val ping by vm.pingResult.collectAsState()
    var latencyDraft by remember(latency) { mutableFloatStateOf(latency.toFloat()) }
    var rawKind by remember { mutableStateOf(AssistantKind.ALEXA) }
    var raw by remember { mutableStateOf("") }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        SettingsCard("🛠 ${s.developerMode}") {
            SwitchRow(s.mockMode, s.mockModeDesc, mock, vm::setMockMode)
            Column(Modifier.fillMaxWidth()) {
                Row {
                    Text(s.latency, Modifier.weight(1f), color = if (mock) Color.Unspecified else MaterialTheme.colorScheme.onSurfaceVariant)
                    Text("${latencyDraft.roundToLong()} ms", fontFamily = com.homecore.smarthome.ui.theme.mono)
                }
                com.homecore.smarthome.ui.components.HomeSlider(
                    value = latencyDraft, onValueChange = { latencyDraft = it }, valueRange = 0f..2000f, steps = 39,
                    onValueChangeFinished = { vm.setLatency(latencyDraft.roundToLong()) }, enabled = mock,
                )
            }
            SwitchRow(s.simulateErrors, s.simulateErrorsDesc, errors) { if (mock) vm.setSimulateErrors(it) }

            Row(verticalAlignment = Alignment.CenterVertically) {
                Button(onClick = { vm.testHubConnection() }) { Icon(Icons.Rounded.NetworkPing, null); Text(" ${s.testHub}") }
            }
            ping?.let { Text(it.text, fontFamily = com.homecore.smarthome.ui.theme.mono, fontSize = 12.sp, color = if (it.isError) MaterialTheme.colorScheme.error else HomeColors.Mint) }

            Text(s.simulateDirective, style = MaterialTheme.typography.labelLarge)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AssistantKind.entries.forEach { k -> AssistChip(onClick = { vm.simulateDirective(k) }, label = { Text(k.title) }) }
            }

            Text(s.customDirective, style = MaterialTheme.typography.labelLarge)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(AssistantKind.ALEXA, AssistantKind.GOOGLE).forEach { k ->
                    FilterChip(selected = rawKind == k, onClick = { rawKind = k }, label = { Text(k.title) })
                }
            }
            // JSON is always LTR, even in Arabic UI.
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                OutlinedTextField(
                    raw, { raw = it }, minLines = 3, maxLines = 8,
                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = com.homecore.smarthome.ui.theme.mono),
                    placeholder = { Text("{ \"directive\": { … } }", fontFamily = com.homecore.smarthome.ui.theme.mono) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            Button(onClick = { vm.simulateRawDirective(rawKind, raw) }, enabled = raw.isNotBlank()) { Text(s.fire) }

            TextButton(onClick = vm::lockDeveloperMode) { Text(s.lockDev) }
        }
        TrafficConsole(vm)
    }
}

@Composable
private fun TrafficConsole(vm: SmartHomeViewModel) {
    val s = LocalStrings.current
    val logs by vm.logs.collectAsState()
    val list = rememberLazyListState()
    var expanded by remember { mutableStateOf<Long?>(null) }
    LaunchedEffect(logs.size) { if (logs.isNotEmpty()) list.animateScrollToItem(logs.lastIndex) }

    SettingsCard(s.console) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("${logs.size} entries · UTC", style = MaterialTheme.typography.labelSmall, modifier = Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurfaceVariant)
            IconButton(onClick = vm::clearLogs) { Icon(Icons.Rounded.DeleteSweep, s.clear) }
        }
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            SelectionContainer {
                LazyColumn(
                    state = list,
                    modifier = Modifier.fillMaxWidth().height(380.dp).clip(RoundedCornerShape(12.dp))
                        .background(Color(0xFF05080F)).padding(8.dp),
                ) {
                    items(logs, key = { it.id }) { e ->
                        LogLine(e, expanded == e.id) { expanded = if (expanded == e.id) null else e.id }
                    }
                }
            }
        }
    }
}

@Composable
private fun LogLine(e: DebugLogEntry, open: Boolean, onClick: () -> Unit) {
    val color = when (e.direction) {
        LogDirection.OUT -> HomeColors.Cyan
        LogDirection.IN -> HomeColors.Mint
        LogDirection.ERROR -> HomeColors.Coral
        LogDirection.INFO -> Color(0xFF9AA6C2)
    }
    val arrow = when (e.direction) { LogDirection.OUT -> "→"; LogDirection.IN -> "←"; LogDirection.ERROR -> "✗"; LogDirection.INFO -> "•" }
    Column(Modifier.fillMaxWidth().clickable(enabled = e.payload != null, onClick = onClick).padding(vertical = 2.dp)) {
        Text(
            buildString {
                append(e.time); append(' ')
                append(e.source?.name?.let { "[$it]" } ?: "[--]"); append(' ')
                append(e.channel.name.padEnd(7)); append(arrow); append(' '); append(e.summary)
                e.latencyMs?.let { append("  (${it}ms)") }
                if (e.payload != null) append(if (open) "  ▾" else "  ▸")
            },
            fontFamily = com.homecore.smarthome.ui.theme.mono, fontSize = 11.sp, color = color,
            fontWeight = if (e.direction == LogDirection.ERROR) FontWeight.Bold else FontWeight.Normal,
        )
        val payload = e.payload
        if (open && payload != null) {
            Text(
                payload, fontFamily = com.homecore.smarthome.ui.theme.mono, fontSize = 10.sp, color = Color(0xFFCFD8EA),
                modifier = Modifier.fillMaxWidth().heightIn(max = 320.dp).padding(start = 12.dp, top = 2.dp, bottom = 4.dp)
                    .background(Color.White.copy(alpha = 0.04f)).padding(6.dp),
            )
        }
    }
}
