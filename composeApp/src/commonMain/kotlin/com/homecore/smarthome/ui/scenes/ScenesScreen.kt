package com.homecore.smarthome.ui.scenes

import com.homecore.smarthome.ui.components.visual

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Bedtime
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.automirrored.rounded.DirectionsWalk
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Thermostat
import androidx.compose.material.icons.rounded.ToggleOn
import androidx.compose.material.icons.rounded.WbSunny
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import com.homecore.smarthome.ui.components.Switch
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
import com.homecore.smarthome.model.AutomationRule
import com.homecore.smarthome.model.SmartDevice
import com.homecore.smarthome.model.AutomationTrigger
import com.homecore.smarthome.model.SmartScene
import com.homecore.smarthome.platform.currentTimeMillis
import com.homecore.smarthome.ui.automation.AutomationEditor
import com.homecore.smarthome.ui.automation.AutomationText
import com.homecore.smarthome.presentation.SmartHomeViewModel
import com.homecore.smarthome.ui.components.GlassPanel
import com.homecore.smarthome.ui.strings.LocalStrings
import com.homecore.smarthome.ui.theme.HomeColors
import com.homecore.smarthome.ui.theme.Lucide
import com.homecore.smarthome.ui.components.HairlineDivider
import com.homecore.smarthome.ui.components.IconTile
import com.homecore.smarthome.ui.components.PageHeader
import com.homecore.smarthome.ui.components.PillButton
import com.homecore.smarthome.ui.components.PillStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width

@Composable
fun ScenesScreen(vm: SmartHomeViewModel, arabic: Boolean, expanded: Boolean) {
    val s = LocalStrings.current
    val scenes by vm.scenes.collectAsState()
    val rules by vm.automations.collectAsState()
    val devices by vm.smartDevices.collectAsState()
    var editing by remember { mutableStateOf<AutomationRule?>(null) }
    var creating by remember { mutableStateOf(false) }
    val editable by vm.supportsEditing.collectAsState()
    var sceneEdit by remember { mutableStateOf<SmartScene?>(null) }
    var sceneNew by remember { mutableStateOf(false) }
    val txt = AutomationText(devices, scenes, arabic)

    val pad = if (expanded) 32.dp else 20.dp
    LazyVerticalGrid(
        columns = GridCells.Adaptive(if (expanded) 240.dp else 200.dp),
        contentPadding = PaddingValues(start = pad, end = pad, top = pad, bottom = 40.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
        modifier = Modifier.fillMaxSize(),
    ) {
        item(span = { GridItemSpan(maxLineSpan) }) {
            PageHeader(
                if (arabic) "المشاهد والأتمتة" else "Scenes & Automation",
                if (arabic) "أجواء الغرف بلمسة واحدة، ومحفزات وشروط وإجراءات على طريقة Home Assistant."
                else "One-tap room moods and Home Assistant–style triggers, conditions, and actions.",
            ) {
                if (editable) PillButton(if (arabic) "مشهد" else "Scene", onClick = { sceneNew = true }, icon = Lucide.Plus, style = PillStyle.Outline)
            }
        }
        items(scenes, key = { it.id }) { scene ->
            SceneCard(
                scene, arabic, devices, if (arabic) s.run else "Activate",
                onRun = { vm.runScene(scene.id) },
                onEdit = if (editable) ({ sceneEdit = scene }) else null,
            )
        }
        item(span = { GridItemSpan(maxLineSpan) }) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 16.dp)) {
                Text(if (arabic) s.automations else "Automation Rules", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                PillButton(if (arabic) "إضافة قاعدة" else "Add Rule", onClick = { creating = true }, icon = Lucide.Plus, style = PillStyle.Outline)
            }
        }
        if (rules.isNotEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
            GlassPanel(Modifier.fillMaxWidth(), contentPadding = 0.dp) {
                Column {
                    rules.forEachIndexed { i, rule ->
                        if (i > 0) HairlineDivider()
                        RuleRow(
                            rule, txt, arabic,
                            onToggle = { vm.setAutomation(rule.id, it) },
                            onRun = { vm.triggerAutomation(rule.id) },
                            onEdit = { editing = rule },
                            onDelete = { vm.deleteAutomation(rule.id) },
                        )
                    }
                }
            }
        }
    }

    if (sceneNew || sceneEdit != null) {
        val target = sceneEdit
        SceneBuilder(
            devices = devices, initial = target, arabic = arabic,
            onSave = { n, ic, ids -> vm.saveSceneFromDevices(n, ic, ids, target?.id); sceneNew = false; sceneEdit = null },
            onDelete = target?.let { t -> { vm.deleteScene(t.id); sceneEdit = null } },
            onDismiss = { sceneNew = false; sceneEdit = null },
        )
    }

    if (creating || editing != null) {
        AutomationEditor(
            initial = editing, devices = devices, scenes = scenes, arabic = arabic,
            onSave = { vm.saveAutomation(it); editing = null; creating = false },
            onDismiss = { editing = null; creating = false },
        )
    }
}

@Composable
private fun SceneCard(scene: SmartScene, arabic: Boolean, devices: List<com.homecore.smarthome.model.SmartDevice>, runLabel: String, onRun: () -> Unit, onEdit: (() -> Unit)?) {
    val (icon, _) = scene.visual()
    val names = scene.commands.mapNotNull { c -> devices.firstOrNull { it.id == c.deviceId }?.displayName(arabic) }.distinct()
    GlassPanel(Modifier.fillMaxWidth(), contentPadding = 20.dp) {
        Column {
            Row(verticalAlignment = Alignment.Top) {
                IconTile(icon, HomeColors.Amber)
                Spacer(Modifier.weight(1f))
                if (onEdit != null) Box(Modifier.size(32.dp).clip(RoundedCornerShape(10.dp)).clickable(onClick = onEdit), contentAlignment = Alignment.Center) {
                    Icon(Lucide.Pencil, if (arabic) "تعديل" else "Edit", Modifier.size(14.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Text(scene.displayName(arabic), style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 16.dp))
            Text(
                names.joinToString(if (arabic) "، " else ", ").ifEmpty { if (arabic) "بلا أجهزة بعد" else "No devices yet" },
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2, minLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 6.dp),
            )
            HairlineDivider(Modifier.padding(top = 16.dp))
            Row(Modifier.fillMaxWidth().padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "${scene.commands.size} ${if (arabic) "أوامر" else "actions"}",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f),
                )
                PillButton(runLabel, onClick = onRun, icon = Lucide.Play, style = PillStyle.Amber)
            }
        }
    }
}

@Composable
private fun RuleRow(
    rule: AutomationRule, txt: AutomationText, arabic: Boolean,
    onToggle: (Boolean) -> Unit, onRun: () -> Unit, onEdit: () -> Unit, onDelete: () -> Unit,
) {
    val s = LocalStrings.current
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(rule.name, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false))
                Text(
                    "  · " + (rule.lastTriggeredMillis?.let { (if (arabic) "آخر تشغيل " else "last run ") + ago(it, arabic) } ?: if (arabic) "لم تُشغَّل بعد" else "never run"),
                    style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Normal, color = muted, maxLines = 1,
                )
            }
            val line = androidx.compose.ui.text.buildAnnotatedString {
                append((if (arabic) s.ifLabel else "IF") + " ")
                append(rule.triggers.joinToString(if (arabic) " أو " else " OR ") { txt.trigger(it) })
                if (rule.conditions.isNotEmpty()) append((if (arabic) " و " else " AND ") + rule.conditions.joinToString(if (arabic) " و " else " AND ") { txt.condition(it) })
                pushStyle(androidx.compose.ui.text.SpanStyle(color = HomeColors.Amber))
                append(" → " + s.thenLabel.let { if (arabic) it else "THEN" } + " ")
                append(rule.actions.joinToString(" → ") { txt.action(it) })
                pop()
            }
            Text(line, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface)
            rule.readOnlyReason?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = muted) }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            RowIcon(Lucide.Play, s.run, onRun)
            if (rule.readOnlyReason == null) RowIcon(Lucide.Pencil, if (arabic) "تعديل" else "Edit", onEdit)
            RowIcon(Lucide.Trash2, if (arabic) "حذف" else "Delete", onDelete, danger = true)
            Spacer(Modifier.width(8.dp))
            com.homecore.smarthome.ui.components.Switch(checked = rule.enabled, onCheckedChange = onToggle, color = Color(0xFFF59E0B))
        }
    }
}

@Composable
private fun RowIcon(icon: androidx.compose.ui.graphics.vector.ImageVector, description: String, onClick: () -> Unit, danger: Boolean = false) {
    Box(Modifier.size(32.dp).clip(RoundedCornerShape(8.dp)).clickable(onClick = onClick), contentAlignment = Alignment.Center) {
        Icon(icon, description, Modifier.size(14.dp), tint = if (danger) HomeColors.Coral.copy(alpha = 0.85f) else MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun Line(tag: String, color: Color, text: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Tag(tag, color)
        Text(" $text", style = MaterialTheme.typography.bodySmall)
    }
}

private fun ago(millis: Long, arabic: Boolean): String {
    val sec = ((currentTimeMillis() - millis) / 1000).coerceAtLeast(0)
    return when {
        sec < 60 -> if (arabic) "منذ $sec ث" else "${sec}s ago"
        sec < 3600 -> if (arabic) "منذ ${sec / 60} د" else "${sec / 60} min ago"
        sec < 86400 -> if (arabic) "منذ ${sec / 3600} س" else "${sec / 3600} h ago"
        else -> if (arabic) "منذ ${sec / 86400} يوم" else "${sec / 86400} d ago"
    }
}

@Composable
private fun Tag(text: String, color: Color) {
    Text(
        text, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, color = color,
        modifier = Modifier.clip(RoundedCornerShape(6.dp)).background(color.copy(alpha = 0.15f)).padding(horizontal = 6.dp, vertical = 1.dp),
    )
}
