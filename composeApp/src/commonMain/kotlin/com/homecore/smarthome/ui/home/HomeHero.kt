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
import kotlinx.coroutines.delay

/** Time-aware greeting, indoor climate and one "what matters now" insight. */
@Composable
fun HomeHero(devices: List<SmartDevice>, arabic: Boolean, statusLine: String, statusIsError: Boolean) {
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

    GlassPanel(Modifier.fillMaxWidth(), tint = glow, contentPadding = 20.dp) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(greeting, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        PulseDot(if (statusIsError) MaterialTheme.colorScheme.error else HomeColors.Mint)
                        Spacer(Modifier.width(6.dp))
                        Text(
                            statusLine, style = MaterialTheme.typography.bodySmall, maxLines = 1,
                            color = if (statusIsError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                if (temps.isNotEmpty()) ClimatePill(Icons.Rounded.Thermostat, "${formatOne(temps.average())}°", HomeColors.Coral)
                if (hums.isNotEmpty()) { Spacer(Modifier.width(8.dp)); ClimatePill(Icons.Rounded.WaterDrop, "${hums.average().toInt()}%", HomeColors.Ice) }
            }
            insight(devices, arabic, hour)?.let { tip ->
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(glow.copy(alpha = 0.10f)).padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.Rounded.AutoAwesome, null, tint = glow, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(8.dp))
                    AnimatedContent(tip, transitionSpec = { fadeIn() togetherWith fadeOut() }) {
                        Text(it, style = MaterialTheme.typography.bodySmall)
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
private fun ClimatePill(icon: ImageVector, value: String, color: Color) {
    Row(
        Modifier.clip(CircleShape).background(color.copy(alpha = 0.14f)).padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, tint = color, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(4.dp))
        Text(value, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
    }
}

/** One-tap scene strip: the most common action is one thumb-press from the home screen. */
@Composable
fun QuickScenes(scenes: List<SmartScene>, arabic: Boolean, onRun: (SmartScene) -> Unit) {
    if (scenes.isEmpty()) return
    var fired by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(fired) { if (fired != null) { delay(1200); fired = null } }
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        scenes.forEach { sc ->
            val (icon, color) = sc.visual()
            val active = fired == sc.id
            Row(
                Modifier.clip(CircleShape)
                    .background(Brush.horizontalGradient(listOf(color.copy(alpha = if (active) 0.55f else 0.22f), color.copy(alpha = 0.06f))))
                    .border(1.dp, color.copy(alpha = if (active) 0.9f else 0.35f), CircleShape)
                    .clickable { fired = sc.id; onRun(sc) }
                    .padding(start = 6.dp, end = 16.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.size(30.dp).clip(CircleShape).background(color.copy(alpha = 0.3f)), contentAlignment = Alignment.Center) {
                    Icon(icon, null, tint = color, modifier = Modifier.size(18.dp))
                }
                Spacer(Modifier.width(8.dp))
                Text(if (active) (if (arabic) "✓ تم" else "✓ Done") else sc.displayName(arabic), style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

/** Room tabs that show at a glance how many things are on inside each room. */
@Composable
fun RoomTabs(all: List<SmartDevice>, selected: RoomId, arabic: Boolean, onSelect: (RoomId) -> Unit) {
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        RoomId.entries.filter { r -> r == RoomId.ALL || all.any { it.room == r } }.forEach { r ->
            val inRoom = if (r == RoomId.ALL) all else all.filter { it.room == r }
            val on = inRoom.count { it.isOn && it.isControllable }
            val sel = selected == r
            val accent = MaterialTheme.colorScheme.primary
            Row(
                Modifier.clip(CircleShape)
                    .background(if (sel) accent.copy(alpha = 0.22f) else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.05f))
                    .border(1.dp, if (sel) accent.copy(alpha = 0.7f) else Color.Transparent, CircleShape)
                    .clickable { onSelect(r) }
                    .padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    if (arabic) r.labelAr else r.labelEn, style = MaterialTheme.typography.labelLarge,
                    color = if (sel) accent else MaterialTheme.colorScheme.onSurface, fontWeight = if (sel) FontWeight.Bold else FontWeight.Medium,
                )
                if (on > 0) {
                    Spacer(Modifier.width(6.dp))
                    Box(Modifier.clip(CircleShape).background(HomeColors.Amber.copy(alpha = 0.25f)).padding(horizontal = 6.dp, vertical = 1.dp)) {
                        Text("$on", style = MaterialTheme.typography.labelSmall, color = HomeColors.Amber, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
    }
}

/** Big, friendly "turn everything here off" — the action people reach for when leaving a room. */
@Composable
fun RoomOffButton(count: Int, arabic: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.clip(CircleShape).background(HomeColors.Coral.copy(alpha = 0.14f)).clickable(onClick = onClick).padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Rounded.PowerSettingsNew, null, tint = HomeColors.Coral, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(6.dp))
        Text(if (arabic) "إطفاء $count" else "Turn off $count", style = MaterialTheme.typography.labelLarge, color = HomeColors.Coral)
    }
}
