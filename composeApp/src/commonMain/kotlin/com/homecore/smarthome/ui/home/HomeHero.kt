package com.homecore.smarthome.ui.home

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Thermostat
import androidx.compose.material.icons.rounded.WaterDrop
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.homecore.smarthome.automation.localHourMinute
import com.homecore.smarthome.model.DeviceType
import com.homecore.smarthome.model.RoomId
import com.homecore.smarthome.model.SmartDevice
import com.homecore.smarthome.model.SmartScene
import com.homecore.smarthome.ui.components.GlassPanel
import com.homecore.smarthome.ui.components.formatOne
import com.homecore.smarthome.ui.components.visual
import com.homecore.smarthome.ui.theme.HomeColors
import com.homecore.smarthome.ui.theme.Lucide
import com.homecore.smarthome.ui.components.CountText
import com.homecore.smarthome.ui.components.PillButton
import com.homecore.smarthome.ui.components.PillStyle
import com.homecore.smarthome.ui.components.SegmentedTabs
import kotlinx.coroutines.delay

/** Time-aware greeting, indoor climate and one "what matters now" insight. */
@Composable
fun HomeHero(devices: List<SmartDevice>, arabic: Boolean, statusLine: String, statusIsError: Boolean, expanded: Boolean = true) {
    var hour by remember { mutableStateOf(localHourMinute().first) }
    LaunchedEffect(Unit) { while (true) { delay(60_000); hour = localHourMinute().first } }
    val (greeting, glow) = when (hour) {
        in 5..11 -> (if (arabic) "صباح الخير" else "Good morning") to HomeColors.Amber
        in 12..16 -> (if (arabic) "طاب يومك" else "Good afternoon") to HomeColors.Cyan
        in 17..21 -> (if (arabic) "مساء الخير" else "Good evening") to HomeColors.Violet
        else -> (if (arabic) "ليلة هادئة" else "Good night") to HomeColors.Ice
    }
    val temps = devices.mapNotNull { it.temperatureC ?: it.ambientTempC }
    val hums = devices.mapNotNull { it.humidityPercent?.toDouble() }

    GlassPanel(Modifier.fillMaxWidth(), tint = glow, glowEnd = true, contentPadding = 24.dp) {
        Column {
            androidx.compose.foundation.layout.FlowRow(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalArrangement = Arrangement.spacedBy(12.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                Column {
                    Text(
                        greeting, style = if (expanded) MaterialTheme.typography.headlineLarge else MaterialTheme.typography.headlineMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 4.dp)) {
                        if (statusIsError) { PulseDot(MaterialTheme.colorScheme.error); Spacer(Modifier.width(6.dp)) }
                        Text(
                            statusLine, style = MaterialTheme.typography.bodyMedium, maxLines = 1,
                            color = if (statusIsError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (temps.isNotEmpty()) ClimateReading(Lucide.Thermometer, "${formatOne(temps.average())}°", HomeColors.Coral)
                    if (hums.isNotEmpty()) ClimateReading(Lucide.Droplets, "${hums.average().toInt()}%", HomeColors.Ice)
                }
            }
            insight(devices, arabic, hour)?.let { tip ->
                Row(
                    Modifier.padding(top = 16.dp).fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(glow.copy(alpha = 0.10f))
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Lucide.Sparkles, null, tint = glow, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(10.dp))
                    AnimatedContent(tip, transitionSpec = { fadeIn() togetherWith fadeOut() }) {
                        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface)
                    }
                }
            }
        }
    }
}

/** Picks the single most useful nudge so the home screen tells you something, not just shows things. */
private fun insight(devices: List<SmartDevice>, arabic: Boolean, hour: Int): String? {
    if (devices.isEmpty()) return null
    val lightsOn = devices.count { it.type == DeviceType.LIGHT && it.isOn }
    val ac = devices.firstOrNull { it.type == DeviceType.AC && it.isOn }
    val lowBattery = devices.firstOrNull { (it.batteryPercent ?: 100) < 20 }
    val offline = devices.count { !it.isOnline }
    val hungry = devices.filter { (it.powerWatts ?: 0.0) > 500 }.maxByOrNull { it.powerWatts ?: 0.0 }
    return when {
        offline > 0 -> if (arabic) "$offline جهاز غير متصل — تحقق من الشبكة" else "$offline device${if (offline > 1) "s are" else " is"} offline — check the network"
        lowBattery != null -> if (arabic) "بطارية ${lowBattery.displayName(true)} منخفضة (${lowBattery.batteryPercent}%)" else "${lowBattery.displayName(false)} battery is low (${lowBattery.batteryPercent}%)"
        hungry != null -> if (arabic) "${hungry.displayName(true)} يستهلك ${hungry.powerWatts?.toInt()} واط الآن" else "${hungry.displayName(false)} is drawing ${hungry.powerWatts?.toInt()} W right now"
        (hour >= 23 || hour < 5) && lightsOn > 0 -> if (arabic) "$lightsOn أضواء ما زالت مضاءة — وقت النوم؟" else "$lightsOn light${if (lightsOn > 1) "s are" else " is"} still on — bedtime?"
        ac != null -> if (arabic) "المكيف يعمل على ${ac.targetTempC}° — 24° توفر الطاقة" else "AC set to ${ac.targetTempC}° — 24° saves energy"
        lightsOn == 0 -> if (arabic) "كل الأضواء مطفأة" else "All lights are off"
        else -> if (arabic) "تلميح: اسحب بإصبعك على بطاقة الضوء لتعديل السطوع" else "Tip: slide across a light card to dim it"
    }
}

@Composable
private fun PulseDot(color: Color) {
    val a by rememberInfiniteTransition().animateFloat(0.35f, 1f, infiniteRepeatable(tween(1100), RepeatMode.Reverse))
    Box(Modifier.size(8.dp).alpha(a).clip(CircleShape).background(color))
}

@Composable
private fun ClimateReading(icon: ImageVector, value: String, color: Color) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, tint = color, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(6.dp))
        Text(value, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold, color = color)
    }
}

/** One-tap scene strip: the most common action is one thumb-press from the home screen. */
@Composable
fun QuickScenes(scenes: List<SmartScene>, arabic: Boolean, onRun: (SmartScene) -> Unit) {
    if (scenes.isEmpty()) return
    var fired by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(fired) { if (fired != null) { delay(1200); fired = null } }
    val outline = MaterialTheme.colorScheme.outline
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        scenes.forEach { sc ->
            val (icon, color) = sc.visual()
            val active = fired == sc.id
            val shape = RoundedCornerShape(12.dp)
            Row(
                Modifier.clip(shape)
                    .background(Brush.horizontalGradient(listOf(color.copy(alpha = if (active) 0.27f else 0.13f), Color.Transparent)))
                    .border(1.dp, if (active) color else outline, shape)
                    .clickable { fired = sc.id; onRun(sc) }
                    .padding(start = 12.dp, end = 14.dp, top = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.size(24.dp).clip(RoundedCornerShape(8.dp)).background(color.copy(alpha = 0.2f)), contentAlignment = Alignment.Center) {
                    Icon(if (active) Lucide.Check else icon, null, tint = color, modifier = Modifier.size(14.dp))
                }
                Spacer(Modifier.width(10.dp))
                Text(
                    if (active) (if (arabic) "تم" else "Done") else sc.displayName(arabic),
                    style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface,
                )
            }
        }
    }
}

/** Room tabs that show at a glance how many things are on inside each room. */
@Composable
fun RoomTabs(all: List<SmartDevice>, selected: RoomId, arabic: Boolean, onSelect: (RoomId) -> Unit) {
    val rooms = RoomId.entries.filter { r -> r == RoomId.ALL || all.any { it.room == r } }
    SegmentedTabs(
        items = rooms, selected = selected, onSelect = onSelect,
        label = { if (arabic) it.labelAr else it.labelEn },
        trailing = { r, _ ->
            val inRoom = if (r == RoomId.ALL) all else all.filter { it.room == r }
            val on = inRoom.count { it.isOn && it.isControllable }
            if (on > 0) CountText(on)
        },
    )
}

/** Big, friendly "turn everything here off" — the action people reach for when leaving a room. */
@Composable
fun RoomOffButton(count: Int, arabic: Boolean, onClick: () -> Unit) {
    PillButton(if (arabic) "إطفاء $count" else "Turn off $count", onClick = onClick, icon = Lucide.Power, style = PillStyle.Danger)
}
