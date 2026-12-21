package com.homecore.smarthome.ui.dashboard

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.homecore.smarthome.entity.EntityState
import com.homecore.smarthome.ui.components.GlassPanel
import com.homecore.smarthome.ui.components.HomeSlider
import com.homecore.smarthome.ui.components.IconTile
import com.homecore.smarthome.ui.components.PillButton
import com.homecore.smarthome.ui.components.PillStyle
import com.homecore.smarthome.ui.strings.LocalStrings
import com.homecore.smarthome.ui.strings.p5
import com.homecore.smarthome.ui.theme.HomeColors
import com.homecore.smarthome.ui.theme.Lucide
import com.homecore.smarthome.ui.theme.mono
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.math.roundToInt

// ---------------------------------------------------------------------- alarm panel

private val ARM_MODES = listOf(
    "armed_home" to 1, "armed_away" to 2, "armed_night" to 4, "armed_vacation" to 32, "armed_custom_bypass" to 16,
)

fun alarmColor(state: String): Color = when (state) {
    "disarmed" -> HomeColors.Mint
    "triggered" -> HomeColors.Coral
    "arming", "pending", "disarming" -> HomeColors.Amber
    else -> HomeColors.Cyan
}

/**
 * HA `alarm-panel` card: the state, a keypad (the code is kept in memory only while typing and is cleared after every
 * action) and the arm buttons the panel supports (`supported_features`), or the card's `states` list.
 */
@Composable
fun AlarmPanelCard(card: JsonObject, modifier: Modifier) {
    val t = LocalStrings.current.p5
    val id = card.s("entity")
    val st = rememberEntity(id)
    val actions = LocalCardActions.current
    val editing = LocalEditing.current
    if (st == null || id == null) {
        GlassPanel(modifier.fillMaxWidth(), contentPadding = 14.dp) { Text(id ?: "alarm_control_panel?", fontFamily = mono, style = MaterialTheme.typography.bodyMedium) }
        return
    }
    var code by remember(id) { mutableStateOf("") }
    val color = alarmColor(st.state)
    val features = st.attributes.d("supported_features")?.toInt() ?: 63
    val wanted = card.arr("states")?.mapNotNull { (it as? JsonPrimitive)?.content }
    val modes = ARM_MODES.filter { (m, bit) -> if (wanted != null) m in wanted else features and bit != 0 }.map { it.first }
    val needsCode = st.attributes.s("code_format") != null
    val lockedOut = st.attributes.s("locked_out_until") != null
    fun send(service: String) {
        if (editing) return
        actions.call("alarm_control_panel", service, if (code.isEmpty()) jsonOf("entity_id" to id) else jsonOf("entity_id" to id, "code" to code))
        code = ""
    }
    GlassPanel(modifier.fillMaxWidth(), tint = color, contentPadding = 16.dp) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                IconTile(if (st.state == "disarmed") Lucide.Shield else Lucide.ShieldAlert, color, size = 44.dp, active = st.state != "disarmed")
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(card.s("name") ?: st.name(), style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(t["alarm_${st.state}"].let { if (it == "alarm_${st.state}") st.state else it }, color = color, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                }
            }
            if (lockedOut) Text(t["locked_out"], color = HomeColors.Coral, style = MaterialTheme.typography.bodySmall)
            val armed = st.state != "disarmed"
            OptionRow {
                if (armed) PillButton(t["disarm"], { send("alarm_disarm") }, style = PillStyle.Danger, icon = Lucide.Shield)
                else modes.forEach { m -> PillButton(t["arm_${m.removePrefix("armed_")}"], { send("alarm_arm_${m.removePrefix("armed_")}") }, style = PillStyle.Outline) }
            }
            if (needsCode) {
                Text(
                    if (code.isEmpty()) t["code"] else "•".repeat(code.length),
                    fontFamily = mono, style = MaterialTheme.typography.titleLarge,
                    color = if (code.isEmpty()) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.semantics { contentDescription = t["code"] },
                )
                Keypad(onDigit = { d -> if (code.length < 12) code += d }, onClear = { code = "" }, clearLabel = t["clear"])
                Text(t["code_note"], style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
            }
        }
    }
}

@Composable
private fun Keypad(onDigit: (String) -> Unit, onClear: () -> Unit, clearLabel: String) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf(listOf("1", "2", "3"), listOf("4", "5", "6"), listOf("7", "8", "9"), listOf("C", "0", "")).forEach { row ->
            // Digits stay left to right in Arabic too, like a phone keypad.
            androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalLayoutDirection provides androidx.compose.ui.unit.LayoutDirection.Ltr) {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    row.forEach { k ->
                        if (k.isEmpty()) Spacer(Modifier.size(52.dp))
                        else Box(
                            Modifier.size(52.dp).clip(CircleShape).background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))
                                .clickable(role = Role.Button, onClickLabel = if (k == "C") clearLabel else k) { if (k == "C") onClear() else onDigit(k) },
                            contentAlignment = Alignment.Center,
                        ) { Text(k, style = MaterialTheme.typography.titleMedium, fontFamily = mono) }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun OptionRow(content: @Composable () -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally), verticalArrangement = Arrangement.spacedBy(6.dp)) { content() }
}

// ---------------------------------------------------------------------- tile features

/** The tile `features` HomeCore draws (HA names); [defaultTileFeatures] picks sensible ones per domain. */
fun defaultTileFeatures(st: EntityState): List<String> = when (st.domain) {
    "cover" -> listOfNotNull("cover-open-close", "cover-position".takeIf { st.attributes["current_position"] != null }, "cover-tilt-position".takeIf { st.attributes["current_tilt_position"] != null })
    "fan" -> listOf("fan-speed")
    "vacuum" -> listOf("vacuum-commands")
    "lawn_mower" -> listOf("lawn-mower-commands")
    "valve" -> listOf("valve-open-close")
    "humidifier" -> listOf("target-humidity")
    "water_heater" -> listOf("water-heater-operation-modes")
    "select", "input_select" -> listOf("select-options")
    "number", "input_number" -> listOf("numeric-input")
    "button", "input_button" -> listOf("button")
    "siren" -> listOf("siren")
    "lock" -> listOf("lock-commands")
    "alarm_control_panel" -> listOf("alarm-modes")
    "update" -> listOf("update-actions")
    "climate" -> listOf("target-temperature")
    else -> emptyList()
}

/** Features of a tile card: its `features` list, or none (as in HA) unless `features: auto`. */
fun tileFeatures(card: JsonObject, st: EntityState): List<String> = when (val f = card["features"]) {
    is JsonArray -> f.mapNotNull { (it as? JsonObject)?.s("type") ?: (it as? JsonPrimitive)?.content }
    is JsonPrimitive -> if (f.content == "auto") defaultTileFeatures(st) else emptyList()
    else -> emptyList()
}

@Composable
fun TileFeatures(features: List<String>, st: EntityState) {
    if (features.isEmpty()) return
    val t = LocalStrings.current.p5
    val actions = LocalCardActions.current
    val editing = LocalEditing.current
    val id = st.entityId
    fun call(domain: String, service: String, vararg data: Pair<String, Any?>) { if (!editing) actions.call(domain, service, jsonOf("entity_id" to id, *data)) }
    Column(Modifier.fillMaxWidth().padding(top = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        features.forEach { f ->
            when (f) {
                "cover-open-close" -> OptionRow {
                    PillButton(t["open"], { call("cover", "open_cover") }, style = PillStyle.Ghost, icon = Lucide.ChevronUp)
                    PillButton(t["stop"], { call("cover", "stop_cover") }, style = PillStyle.Ghost, icon = Lucide.Square)
                    PillButton(t["close"], { call("cover", "close_cover") }, style = PillStyle.Ghost, icon = Lucide.ChevronDown)
                }
                "cover-position" -> LabeledSlider(t["position"], st.attributes.d("current_position") ?: 0.0, 0f..100f, "%") { call("cover", "set_cover_position", "position" to it.roundToInt()) }
                "cover-tilt-position" -> LabeledSlider(t["tilt"], st.attributes.d("current_tilt_position") ?: 0.0, 0f..100f, "%") { call("cover", "set_cover_tilt_position", "tilt_position" to it.roundToInt()) }
                "fan-speed" -> LabeledSlider(t["speed"], st.attributes.d("percentage") ?: 0.0, 0f..100f, "%") { call("fan", "set_percentage", "percentage" to it.roundToInt()) }
                "vacuum-commands" -> OptionRow {
                    PillButton(t["start"], { call("vacuum", "start") }, style = PillStyle.Ghost, icon = Lucide.Play)
                    PillButton(t["pause"], { call("vacuum", "pause") }, style = PillStyle.Ghost, icon = Lucide.Pause)
                    PillButton(t["return_home"], { call("vacuum", "return_to_base") }, style = PillStyle.Ghost, icon = Lucide.House)
                    PillButton(t["locate"], { call("vacuum", "locate") }, style = PillStyle.Ghost, icon = Lucide.MapPin)
                }
                "lawn-mower-commands" -> OptionRow {
                    PillButton(t["mow"], { call("lawn_mower", "start_mowing") }, style = PillStyle.Ghost, icon = Lucide.Play)
                    PillButton(t["pause"], { call("lawn_mower", "pause") }, style = PillStyle.Ghost, icon = Lucide.Pause)
                    PillButton(t["return_home"], { call("lawn_mower", "dock") }, style = PillStyle.Ghost, icon = Lucide.House)
                }
                "valve-open-close" -> OptionRow {
                    PillButton(t["open"], { call("valve", "open_valve") }, style = PillStyle.Ghost)
                    PillButton(t["close"], { call("valve", "close_valve") }, style = PillStyle.Ghost)
                }
                "target-humidity" -> LabeledSlider(t["humidity"], st.attributes.d("humidity") ?: 50.0, (st.attributes.d("min_humidity") ?: 0.0).toFloat()..(st.attributes.d("max_humidity") ?: 100.0).toFloat(), "%") { call("humidifier", "set_humidity", "humidity" to it.roundToInt()) }
                "target-temperature" -> LabeledSlider(t["target"], st.attributes.d("temperature") ?: 21.0, (st.attributes.d("min_temp") ?: 7.0).toFloat()..(st.attributes.d("max_temp") ?: 35.0).toFloat(), "°", step = 0.5f) {
                    call(st.domain, "set_temperature", "temperature" to (it * 2).roundToInt() / 2.0)
                }
                "water-heater-operation-modes" -> Options((st.attributes["operation_list"] as? JsonArray)?.map { (it as JsonPrimitive).content }.orEmpty(), st.attributes.s("operation_mode")) { call("water_heater", "set_operation_mode", "operation_mode" to it) }
                "select-options" -> Options((st.attributes["options"] as? JsonArray)?.map { (it as JsonPrimitive).content }.orEmpty(), st.state) { call(st.domain, "select_option", "option" to it) }
                "numeric-input" -> {
                    val min = (st.attributes.d("min") ?: 0.0).toFloat(); val max = (st.attributes.d("max") ?: 100.0).toFloat()
                    LabeledSlider(t["value"], st.state.toDoubleOrNull() ?: min.toDouble(), min..max, st.unit(), step = (st.attributes.d("step") ?: 1.0).toFloat()) { call(st.domain, "set_value", "value" to it.toDouble()) }
                }
                "button" -> OptionRow { PillButton(t["press"], { call(st.domain, "press") }, style = PillStyle.Ghost, icon = Lucide.MousePointerClick) }
                "siren" -> OptionRow {
                    PillButton(t["fire"], { call("siren", "turn_on") }, style = PillStyle.Danger, icon = Lucide.Bell)
                    PillButton(t["turn_off"], { call("siren", "turn_off") }, style = PillStyle.Ghost)
                }
                "lock-commands" -> OptionRow {
                    PillButton(t["lock"], { call("lock", "lock") }, style = PillStyle.Ghost, icon = Lucide.Lock)
                    PillButton(t["unlock"], { call("lock", "unlock") }, style = PillStyle.Ghost)
                }
                "update-actions" -> if (st.state == "on") OptionRow {
                    PillButton(t["install"], { call("update", "install") }, style = PillStyle.Outline, icon = Lucide.Download)
                    PillButton(t["skip"], { call("update", "skip") }, style = PillStyle.Ghost)
                }
                "alarm-modes" -> Text(t["alarm_${st.state}"], style = MaterialTheme.typography.bodySmall, color = alarmColor(st.state))
            }
        }
    }
}

@Composable
private fun LabeledSlider(label: String, value: Double, range: ClosedFloatingPointRange<Float>, unit: String, step: Float = 1f, onSet: (Float) -> Unit) {
    var local by remember(value) { mutableStateOf(value.toFloat().coerceIn(range)) }
    Column {
        Row(Modifier.fillMaxWidth()) {
            Text(label, Modifier.weight(1f), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(formatNum(((local / step).roundToInt() * step).toDouble()) + unit, style = MaterialTheme.typography.labelMedium, fontFamily = mono)
        }
        Spacer(Modifier.height(2.dp))
        HomeSlider(local, { local = it }, valueRange = range, onValueChangeFinished = { onSet(local) })
    }
}

@Composable
private fun Options(options: List<String>, current: String?, onPick: (String) -> Unit) = OptionRow {
    options.take(12).forEach { o ->
        Box(
            Modifier.clip(RoundedCornerShape(10.dp))
                .background(if (o == current) MaterialTheme.colorScheme.primary.copy(alpha = 0.25f) else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f))
                .clickable(role = Role.Button) { onPick(o) }.padding(horizontal = 10.dp, vertical = 6.dp),
        ) { Text(o.replace('_', ' '), style = MaterialTheme.typography.labelMedium) }
    }
}
