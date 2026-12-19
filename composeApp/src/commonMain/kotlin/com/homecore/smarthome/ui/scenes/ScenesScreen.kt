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
import androidx.compose.material3.Switch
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

    Box(Modifier.fillMaxSize()) {
        LazyVerticalGrid(
            columns = GridCells.Adaptive(if (expanded) 220.dp else 156.dp),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 96.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.fillMaxSize(),
        ) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(s.oneTapScenes, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                    if (editable) androidx.compose.material3.FilledTonalButton(onClick = { sceneNew = true }) {
                        Icon(Icons.Rounded.Add, null); Text(if (arabic) " مشهد" else " Scene")
                    }
                }
            }
            items(scenes, key = { it.id }) { scene ->
                Box {
                    SceneCard(scene, arabic, s.run) { vm.runScene(scene.id) }
                    if (editable) androidx.compose.material3.IconButton(onClick = { sceneEdit = scene }, modifier = Modifier.align(Alignment.TopEnd)) {
                        Icon(Icons.Rounded.Edit, if (arabic) "تعديل" else "Edit", modifier = Modifier.size(18.dp))
                    }
                }
            }
            item(span = { GridItemSpan(maxLineSpan) }) {
                Text(s.automations, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 12.dp))
            }
            items(rules, key = { it.id }, span = { GridItemSpan(maxLineSpan) }) { rule ->
                RuleCard(
                    rule, txt, arabic,
                    onToggle = { vm.setAutomation(rule.id, it) },
                    onRun = { vm.triggerAutomation(rule.id) },
                    onEdit = { editing = rule },
                    onDelete = { vm.deleteAutomation(rule.id) },
                )
            }
        }
        ExtendedFloatingActionButton(
            onClick = { creating = true },
            icon = { Icon(Icons.Rounded.Add, null) },
            text = { Text(if (arabic) "أتمتة" else "Automation") },
            modifier = Modifier.align(Alignment.BottomEnd).padding(20.dp),
        )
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
private fun SceneCard(scene: SmartScene, arabic: Boolean, runLabel: String, onRun: () -> Unit) {
    val (icon, color) = scene.visual()
    GlassPanel(Modifier.clip(RoundedCornerShape(24.dp)).clickable(onClick = onRun), tint = color) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Box(Modifier.size(44.dp).clip(CircleShape).background(color.copy(alpha = 0.25f)), contentAlignment = Alignment.Center) {
                Icon(icon, null, tint = color)
            }
            Text(scene.displayName(arabic), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Text(
                (if (scene.commands.isNotEmpty()) "${scene.commands.size} ${if (arabic) "أوامر" else "actions"} · " else "") + runLabel,
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun RuleCard(
    rule: AutomationRule, txt: AutomationText, arabic: Boolean,
    onToggle: (Boolean) -> Unit, onRun: () -> Unit, onEdit: () -> Unit, onDelete: () -> Unit,
) {
    val s = LocalStrings.current
    GlassPanel(Modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    when (rule.triggers.firstOrNull()) {
                        is AutomationTrigger.Time -> Icons.Rounded.Schedule
                        is AutomationTrigger.State -> Icons.Rounded.ToggleOn
                        else -> Icons.Rounded.Thermostat
                    },
                    null, tint = MaterialTheme.colorScheme.secondary,
                )
                Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                    Text(rule.name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    Text(
                        rule.lastTriggeredMillis?.let { (if (arabic) "آخر تشغيل: " else "Last triggered: ") + ago(it, arabic) }
                            ?: if (arabic) "لم تُشغَّل بعد" else "Never triggered",
                        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(checked = rule.enabled, onCheckedChange = onToggle)
            }
            rule.triggers.forEach { Line(s.ifLabel.takeIf { arabic } ?: "WHEN", HomeColors.Violet, txt.trigger(it)) }
            rule.conditions.forEach { Line(if (arabic) "و" else "AND IF", HomeColors.Amber, txt.condition(it)) }
            rule.actions.forEach { Line(s.thenLabel, HomeColors.Cyan, txt.action(it)) }
            rule.readOnlyReason?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            Row(horizontalArrangement = Arrangement.End, modifier = Modifier.fillMaxWidth()) {
                IconButton(onClick = onRun) { Icon(Icons.Rounded.PlayArrow, s.run) }
                if (rule.readOnlyReason == null) IconButton(onClick = onEdit) { Icon(Icons.Rounded.Edit, null) }
                IconButton(onClick = onDelete) { Icon(Icons.Rounded.Delete, null, tint = MaterialTheme.colorScheme.error) }
            }
        }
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
