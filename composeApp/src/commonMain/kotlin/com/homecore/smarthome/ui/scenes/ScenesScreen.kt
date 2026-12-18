package com.homecore.smarthome.ui.scenes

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
import androidx.compose.material.icons.rounded.Bedtime
import androidx.compose.material.icons.automirrored.rounded.DirectionsWalk
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Thermostat
import androidx.compose.material.icons.rounded.ToggleOn
import androidx.compose.material.icons.rounded.WbSunny
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.homecore.smarthome.model.AutomationRule
import com.homecore.smarthome.model.SmartDevice
import com.homecore.smarthome.model.TriggerType
import com.homecore.smarthome.presentation.SmartHomeViewModel
import com.homecore.smarthome.ui.components.GlassPanel
import com.homecore.smarthome.ui.strings.LocalStrings
import com.homecore.smarthome.ui.theme.HomeColors

@Composable
fun ScenesScreen(vm: SmartHomeViewModel, arabic: Boolean, expanded: Boolean) {
    val s = LocalStrings.current
    val scenes by vm.scenes.collectAsState()
    val rules by vm.automations.collectAsState()
    val devices by vm.devices.collectAsState()

    LazyVerticalGrid(
        columns = GridCells.Adaptive(if (expanded) 220.dp else 156.dp),
        contentPadding = PaddingValues(16.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        modifier = Modifier.fillMaxSize(),
    ) {
        item(span = { GridItemSpan(maxLineSpan) }) {
            Text(s.oneTapScenes, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        }
        items(scenes, key = { it.id }) { scene ->
            val (icon, color) = when (scene.icon) {
                "sunny" -> Icons.Rounded.WbSunny to HomeColors.Amber
                "movie" -> Icons.Rounded.Movie to HomeColors.Violet
                "away" -> Icons.AutoMirrored.Rounded.DirectionsWalk to HomeColors.Mint
                else -> Icons.Rounded.Bedtime to HomeColors.Ice
            }
            GlassPanel(
                Modifier.clip(RoundedCornerShape(24.dp)).clickable { vm.runScene(scene.id) },
                tint = color,
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Box(Modifier.size(44.dp).clip(CircleShape).background(color.copy(alpha = 0.25f)), contentAlignment = Alignment.Center) {
                        Icon(icon, null, tint = color)
                    }
                    Text(scene.displayName(arabic), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Text(
                        "${scene.commands.size} ${if (arabic) "أوامر" else "actions"} · ${s.run}",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        item(span = { GridItemSpan(maxLineSpan) }) {
            Text(s.automations, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 12.dp))
        }
        items(rules, key = { it.id }, span = { GridItemSpan(maxLineSpan) }) { rule ->
            RuleRow(rule, devices, arabic, onToggle = { vm.setAutomation(rule.id, it) })
        }
    }
}

@Composable
private fun RuleRow(rule: AutomationRule, devices: List<SmartDevice>, arabic: Boolean, onToggle: (Boolean) -> Unit) {
    val s = LocalStrings.current
    fun name(id: String?) = devices.firstOrNull { it.id == id }?.displayName(arabic) ?: id.orEmpty()
    val trigger = when (rule.triggerType) {
        TriggerType.TIME -> if (arabic) "الساعة ${rule.triggerValue}" else "Time is ${rule.triggerValue}"
        TriggerType.SENSOR_ABOVE -> if (arabic) "${name(rule.triggerDeviceId)} > ${rule.triggerValue}°" else "${name(rule.triggerDeviceId)} > ${rule.triggerValue}°C"
        TriggerType.SENSOR_BELOW -> if (arabic) "${name(rule.triggerDeviceId)} < ${rule.triggerValue}°" else "${name(rule.triggerDeviceId)} < ${rule.triggerValue}°C"
        TriggerType.DEVICE_ON -> if (arabic) "${name(rule.triggerDeviceId)} يعمل ${rule.triggerValue}" else "${name(rule.triggerDeviceId)} on for ${rule.triggerValue}"
    }
    val a = rule.action
    val action = buildString {
        append(name(a.deviceId)); append(" → ")
        append(listOfNotNull(
            a.isOn?.let { if (it) s.on else s.off },
            a.brightness?.let { "$it%" },
            a.targetTempC?.let { "$it°" },
            a.acMode?.name?.lowercase(),
        ).joinToString(" · "))
    }
    GlassPanel(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                when (rule.triggerType) { TriggerType.TIME -> Icons.Rounded.Schedule; TriggerType.DEVICE_ON -> Icons.Rounded.ToggleOn; else -> Icons.Rounded.Thermostat },
                null, tint = MaterialTheme.colorScheme.secondary,
            )
            Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                Text(rule.name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Row { Tag(s.ifLabel, HomeColors.Violet); Text(" $trigger", style = MaterialTheme.typography.bodySmall) }
                Row { Tag(s.thenLabel, HomeColors.Cyan); Text(" $action", style = MaterialTheme.typography.bodySmall) }
            }
            Switch(checked = rule.enabled, onCheckedChange = onToggle)
        }
    }
}

@Composable
private fun Tag(text: String, color: Color) {
    Text(
        text, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, color = color,
        modifier = Modifier.clip(RoundedCornerShape(6.dp)).background(color.copy(alpha = 0.15f)).padding(horizontal = 6.dp, vertical = 1.dp),
    )
}
