package com.homecore.smarthome.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Hub
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.LinkOff
import androidx.compose.material.icons.rounded.RecordVoiceOver
import androidx.compose.material.icons.rounded.Speaker
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material.icons.rounded.Webhook
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.homecore.smarthome.platform.currentTimeMillis
import com.homecore.smarthome.presentation.SmartHomeViewModel
import com.homecore.smarthome.ui.components.GlassPanel
import com.homecore.smarthome.ui.strings.LocalStrings
import com.homecore.smarthome.voice.AssistantKind
import com.homecore.smarthome.voice.AssistantStatus

private fun AssistantKind.color() = when (this) {
    AssistantKind.ALEXA -> Color(0xFF31C4F3)
    AssistantKind.GOOGLE -> Color(0xFF4285F4)
    AssistantKind.SIRI -> Color(0xFFB36BFF)
    AssistantKind.WEBHOOK -> Color(0xFFFF8A3D)
}

private fun AssistantKind.icon() = when (this) {
    AssistantKind.ALEXA -> Icons.Rounded.Speaker
    AssistantKind.GOOGLE -> Icons.Rounded.Hub
    AssistantKind.SIRI -> Icons.Rounded.RecordVoiceOver
    AssistantKind.WEBHOOK -> Icons.Rounded.Webhook
}

private fun AssistantKind.examples(ar: Boolean): List<String> = when (this) {
    AssistantKind.ALEXA -> if (ar) listOf("أليكسا، شغلي نور الصالة", "أليكسا، اضبطي مكيف الصالة على 22") else listOf("Alexa, turn on Living Room Light", "Alexa, set Living Room AC to 22")
    AssistantKind.GOOGLE -> if (ar) listOf("Ok Google، طفي الغلاية", "Ok Google، ليلة فيلم") else listOf("Hey Google, dim the Bedroom Lamp to 30%", "Hey Google, activate Movie Night")
    AssistantKind.SIRI -> if (ar) listOf("يا سيري، صباح الخير في هوم كور") else listOf("Hey Siri, Good Morning in HomeCore", "Hey Siri, run Away Mode in HomeCore")
    AssistantKind.WEBHOOK -> listOf("POST {\"event\":\"device_state_changed\", ...}", "IFTTT Maker: value1 / value2 / value3")
}

@Composable
fun VoiceAssistantsScreen(vm: SmartHomeViewModel, arabic: Boolean, onBack: () -> Unit) {
    val s = LocalStrings.current
    val status by vm.assistants.collectAsState()
    val webhook by vm.webhookUrl.collectAsState()
    var url by remember(webhook) { mutableStateOf(webhook) }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Column(Modifier.widthIn(max = 760.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, s.back) }
                Text(s.voiceAssistants, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            }
            AssistantKind.entries.forEach { kind ->
                AssistantCard(status.getValue(kind), arabic, onLink = { vm.toggleAssistant(kind) }, onSync = { vm.syncAssistant(kind) }) {
                    if (kind == AssistantKind.WEBHOOK) {
                        OutlinedTextField(
                            url, { url = it }, label = { Text(s.webhookUrl) }, singleLine = true,
                            placeholder = { Text("https://maker.ifttt.com/trigger/{event}/with/key/…") },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        if (url != webhook) OutlinedButton(onClick = { vm.setWebhookUrl(url.trim()) }) { Text(s.save) }
                    }
                }
            }
            SettingsCard(s.platformShortcuts) {
                Text(
                    if (arabic) "أندرويد: shortcuts.xml لأوامر Google Assistant App Actions.\niOS: ‏SmartHomeIntents.swift (AppIntents) لاختصارات سيري.\nسطح المكتب: لوحة الأوامر النصية."
                    else "Android: shortcuts.xml declares Google Assistant App Actions + dynamic shortcuts.\niOS: SmartHomeIntents.swift exposes AppIntents / Siri Shortcuts.\nDesktop: keyboard-first command palette.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

@Composable
private fun AssistantCard(st: AssistantStatus, arabic: Boolean, onLink: () -> Unit, onSync: () -> Unit, extra: @Composable () -> Unit) {
    val s = LocalStrings.current
    val color = st.kind.color()
    GlassPanel(Modifier.fillMaxWidth(), tint = if (st.linked) color else null) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(44.dp).clip(CircleShape).background(color.copy(alpha = 0.2f)), contentAlignment = Alignment.Center) {
                    Icon(st.kind.icon(), null, tint = color)
                }
                Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                    Text(st.kind.title, fontWeight = FontWeight.SemiBold)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(8.dp).clip(CircleShape).background(if (st.linked) Color(0xFF5BE3A8) else Color.Gray))
                        Text(
                            " " + (if (st.linked) s.linked else s.notLinked) +
                                (st.lastSyncMillis?.let { " · ${s.lastSync} ${((currentTimeMillis() - it) / 1000)}s" } ?: ""),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                if (st.busy) CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
            }
            st.lastMessage?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            extra()
            Text(s.examples, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            st.kind.examples(arabic).forEach { Text("“$it”", style = MaterialTheme.typography.bodySmall) }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (st.linked) {
                    OutlinedButton(onClick = onLink, enabled = !st.busy) { Icon(Icons.Rounded.LinkOff, null); Text(" ${s.unlink}") }
                    Button(onClick = onSync, enabled = !st.busy) { Icon(Icons.Rounded.Sync, null); Text(" ${s.sync}") }
                } else {
                    Button(onClick = onLink, enabled = !st.busy) { Icon(Icons.Rounded.Link, null); Text(" ${s.link}") }
                }
            }
        }
    }
}
