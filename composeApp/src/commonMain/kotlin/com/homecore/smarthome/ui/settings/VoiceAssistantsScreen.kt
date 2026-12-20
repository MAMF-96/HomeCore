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
import com.homecore.smarthome.ui.components.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import com.homecore.smarthome.ui.components.OutlinedButton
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
import androidx.compose.foundation.clickable
import androidx.compose.ui.unit.sp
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

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 28.dp)) {
        Column(Modifier.widthIn(max = 1020.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(36.dp).clip(androidx.compose.foundation.shape.RoundedCornerShape(12.dp)).clickable(onClick = onBack), contentAlignment = Alignment.Center) {
                    Icon(com.homecore.smarthome.ui.theme.Lucide.ArrowLeft, s.back, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Column(Modifier.padding(start = 8.dp)) {
                    Text(s.voiceAssistants, style = MaterialTheme.typography.headlineSmall)
                    Text(
                        if (arabic) "إدارة منظومات المنزل الذكي المرتبطة ومزامنة قائمة الأجهزة." else "Manage linked smart home ecosystems and trigger device graph sync.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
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
    GlassPanel(Modifier.fillMaxWidth(), contentPadding = 20.dp) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                com.homecore.smarthome.ui.components.IconTile(st.kind.icon(), color)
                Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                    Text(st.kind.title, style = MaterialTheme.typography.titleMedium)
                    st.lastSyncMillis?.let {
                        Text("${s.lastSync} ${((currentTimeMillis() - it) / 1000)}s", fontFamily = com.homecore.smarthome.ui.theme.mono, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                Text(
                    if (st.linked) s.linked else s.notLinked, style = MaterialTheme.typography.labelMedium,
                    color = if (st.linked) Color(0xFF5BE3A8) else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (st.busy) CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
            }
            st.lastMessage?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            extra()
            Text(s.examples, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            st.kind.examples(arabic).forEach { Text("“$it”", fontFamily = com.homecore.smarthome.ui.theme.mono, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurface) }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (st.linked) {
                    com.homecore.smarthome.ui.components.PillButton(s.unlink, onClick = onLink, enabled = !st.busy, icon = com.homecore.smarthome.ui.theme.Lucide.Unlink2, style = com.homecore.smarthome.ui.components.PillStyle.Outline)
                    com.homecore.smarthome.ui.components.PillButton(s.sync, onClick = onSync, enabled = !st.busy, icon = com.homecore.smarthome.ui.theme.Lucide.RefreshCw)
                } else {
                    com.homecore.smarthome.ui.components.PillButton(s.link, onClick = onLink, enabled = !st.busy, icon = com.homecore.smarthome.ui.theme.Lucide.Link2)
                }
            }
        }
    }
}
