package com.homecore.smarthome.ui.scenes

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import com.homecore.smarthome.ui.components.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import com.homecore.smarthome.ui.components.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.homecore.smarthome.model.SmartDevice
import com.homecore.smarthome.model.SmartScene
import com.homecore.smarthome.ui.components.GlassPanel
import com.homecore.smarthome.ui.components.icon
import com.homecore.smarthome.ui.components.statusLine
import com.homecore.smarthome.ui.components.visual
import com.homecore.smarthome.ui.strings.LocalStrings

/**
 * "Set the room the way you like it, then press save": the scene captures the live state of the
 * ticked devices. No forms full of numbers.
 */
@Composable
fun SceneBuilder(
    devices: List<SmartDevice>,
    initial: SmartScene?,
    arabic: Boolean,
    onSave: (name: String, icon: String, ids: Set<String>) -> Unit,
    onDelete: (() -> Unit)?,
    onDismiss: () -> Unit,
) {
    val s = LocalStrings.current
    val controllable = devices.filter { it.isControllable }
    var name by remember { mutableStateOf(initial?.displayName(arabic) ?: "") }
    var icon by remember { mutableStateOf(initial?.icon ?: "sunny") }
    var picked by remember {
        mutableStateOf(
            (initial?.commands?.map { it.deviceId }?.toSet() ?: controllable.filter { it.isOn }.map { it.id }.toSet())
                .intersect(controllable.map { it.id }.toSet()),
        )
    }
    Dialog(onDismissRequest = onDismiss) {
        GlassPanel(Modifier.widthIn(max = 520.dp).fillMaxWidth(), strong = true, opaque = true, contentPadding = 20.dp) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    if (initial == null) (if (arabic) "مشهد جديد" else "New scene") else (if (arabic) "تعديل المشهد" else "Edit scene"),
                    style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold,
                )
                Text(
                    if (arabic) "اضبط أجهزتك كما تحب، ثم احفظ — يلتقط المشهد حالتها الحالية."
                    else "Set your devices the way you like them, then save — the scene captures their current state.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(name, { name = it }, label = { Text(if (arabic) "اسم المشهد" else "Scene name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    listOf("sunny", "movie", "away", "night").forEach { key ->
                        val (ic, color) = SmartScene("", "", "", key, emptyList()).visual()
                        Box(
                            Modifier.size(44.dp).clip(CircleShape).background(color.copy(alpha = if (icon == key) 0.35f else 0.1f))
                                .border(2.dp, if (icon == key) color else color.copy(alpha = 0f), CircleShape).clickable { icon = key },
                            contentAlignment = Alignment.Center,
                        ) { Icon(ic, key, tint = color) }
                    }
                }
                Column(Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState())) {
                    controllable.forEach { d ->
                        Row(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable { picked = if (d.id in picked) picked - d.id else picked + d.id }.padding(vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(checked = d.id in picked, onCheckedChange = { picked = if (it) picked + d.id else picked - d.id })
                            Icon(d.type.icon(), null, modifier = Modifier.size(18.dp))
                            Column(Modifier.weight(1f).padding(start = 8.dp)) {
                                Text(d.displayName(arabic), maxLines = 1)
                                Text(d.statusLine(s), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    if (onDelete != null) TextButton(onClick = onDelete) { Text(if (arabic) "حذف" else "Delete", color = MaterialTheme.colorScheme.error) }
                    Box(Modifier.weight(1f))
                    TextButton(onClick = onDismiss) { Text(if (arabic) "إلغاء" else "Cancel") }
                    Button(enabled = name.isNotBlank() && picked.isNotEmpty(), onClick = { onSave(name.trim(), icon, picked) }) {
                        Text(if (arabic) "حفظ (${picked.size})" else "Save (${picked.size})")
                    }
                }
            }
        }
    }
}
