package com.homecore.smarthome.ui.dashboard

import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import com.homecore.smarthome.entity.EntityState
import com.homecore.smarthome.history.Sample
import com.homecore.smarthome.hub.TemplateRender
import com.homecore.smarthome.model.SmartDevice
import com.homecore.smarthome.ui.theme.HomeColors
import com.homecore.smarthome.ui.theme.Lucide
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull

/**
 * A number with its unit, kept left-to-right inside right-to-left text (Arabic): without the isolate the unit and
 * the sign move to the wrong side of the number.
 */
fun ltrIsolate(text: String): String = "\u2066$text\u2069"

/** What cards may do; one instance per dashboard screen (provided through [LocalCardActions]). */
interface CardActions {
    fun toggle(entityId: String)
    fun call(domain: String, service: String, data: JsonObject)
    /** `navigate` tap actions: a view path. */
    fun navigate(path: String) {}
    suspend fun renderTemplate(template: String): String
    /** Renders [template] and reports what it reads (cards re-render only when those change). */
    suspend fun renderTemplateWithListeners(template: String): TemplateRender =
        TemplateRender(renderTemplate(template), emptySet(), emptySet(), allStates = true, usesNow = true)
    fun history(entityId: String): List<Sample> = emptyList()
    fun cameraDevice(entityId: String): SmartDevice? = null
}

object NoCardActions : CardActions {
    override fun toggle(entityId: String) {}
    override fun call(domain: String, service: String, data: JsonObject) {}
    override suspend fun renderTemplate(template: String): String = template
}

val LocalCardActions = staticCompositionLocalOf<CardActions> { NoCardActions }
/** All entity states as one [State]: cards read single entities through [rememberEntity], so they only recompose on their own changes. */
val LocalEntities = staticCompositionLocalOf<State<Map<String, EntityState>>> { mutableStateOf(emptyMap()) }
/** True while editing: conditional cards show their content dimmed, taps do nothing. */
val LocalEditing = staticCompositionLocalOf { false }

@Composable
fun rememberEntity(entityId: String?): EntityState? {
    val all = LocalEntities.current
    val st = remember(entityId, all) { derivedStateOf { entityId?.let { all.value[it] } } }
    return st.value
}

// ---------------------------------------------------------------------- JSON helpers

fun JsonObject.s(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString || it.content != "null" }?.content
fun JsonObject.d(key: String): Double? = (this[key] as? JsonPrimitive)?.doubleOrNull
fun JsonObject.b(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull
fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject
fun JsonObject.arr(key: String): JsonArray? = this[key] as? JsonArray
fun JsonObject.cards(key: String = "cards"): List<JsonObject> = arr(key)?.mapNotNull { it as? JsonObject }.orEmpty()

/** `entities:` rows as (entity id, row config); strings and `{entity: …}` objects. */
fun JsonObject.entityRows(): List<Pair<String, JsonObject>> = arr("entities")?.mapNotNull { e ->
    when (e) {
        is JsonPrimitive -> e.content.takeIf { it.contains('.') }?.let { it to JsonObject(emptyMap()) }
        is JsonObject -> e.s("entity")?.let { it to e }
        else -> null
    }
}.orEmpty()

fun jsonOf(vararg pairs: Pair<String, Any?>): JsonObject = JsonObject(pairs.mapNotNull { (k, v) ->
    val e: JsonElement? = when (v) {
        null -> null
        is JsonElement -> v
        is String -> JsonPrimitive(v)
        is Number -> JsonPrimitive(v)
        is Boolean -> JsonPrimitive(v)
        else -> JsonPrimitive(v.toString())
    }
    e?.let { k to it }
}.toMap())

// ---------------------------------------------------------------------- entity presentation

fun EntityState.name(): String = attributes.s("friendly_name") ?: objectId.replace('_', ' ').replaceFirstChar { it.uppercase() }
fun EntityState.attrNum(key: String): Double? = attributes.d(key)
fun EntityState.unit(): String = attributes.s("unit_of_measurement").orEmpty()

val ON_STATES = setOf("on", "open", "opening", "playing", "home", "unlocked", "heat", "cool", "heat_cool", "auto", "dry", "fan_only", "active", "above_horizon")

fun EntityState.isActive(): Boolean = state in ON_STATES

fun isToggleable(entityId: String): Boolean = entityId.substringBefore('.') in setOf(
    "light", "switch", "fan", "input_boolean", "automation", "lock", "cover", "media_player", "siren", "humidifier", "valve",
)

fun isPressable(entityId: String): Boolean = entityId.substringBefore('.') in setOf("scene", "script", "button", "input_button")

fun EntityState.display(): String {
    val num = state.toDoubleOrNull()
    val unit = unit()
    return when {
        state == "unavailable" || state == "unknown" -> state
        num != null -> formatNum(num) + if (unit.isNotEmpty()) " $unit" else ""
        else -> state.replace('_', ' ').replaceFirstChar { it.uppercase() }
    }
}

fun formatNum(v: Double): String {
    val r = kotlin.math.round(v * 10) / 10
    return if (r == kotlin.math.floor(r)) r.toLong().toString() else r.toString()
}

fun domainColor(domain: String): Color = when (domain) {
    "light" -> HomeColors.Amber
    "climate", "water_heater" -> HomeColors.Coral
    "sensor", "cover", "weather" -> HomeColors.Ice
    "binary_sensor", "media_player", "scene" -> HomeColors.Violet
    "lock", "script", "input_boolean", "counter", "timer" -> HomeColors.Mint
    else -> HomeColors.Cyan
}

/** `mdi:` icon names (and plain domains) mapped onto the app's Lucide set. */
fun iconFor(icon: String?, entityId: String? = null, deviceClass: String? = null): ImageVector {
    val name = icon?.substringAfter(':')?.lowercase()
    if (name != null) KEYWORDS.firstOrNull { (k, _) -> name.contains(k) }?.let { return it.second }
    deviceClass?.let { dc -> DEVICE_CLASS[dc]?.let { return it } }
    return DOMAIN_ICON[entityId?.substringBefore('.')] ?: Lucide.CircleDot
}

private val KEYWORDS: List<Pair<String, ImageVector>> by lazy {
    listOf(
        "lightbulb" to Lucide.Lightbulb, "lamp" to Lucide.Lightbulb, "light" to Lucide.Lightbulb, "ceiling" to Lucide.Lightbulb,
        "thermostat" to Lucide.Thermometer, "thermometer" to Lucide.Thermometer, "temperature" to Lucide.Thermometer, "heat" to Lucide.Thermometer,
        "water" to Lucide.Droplets, "humidity" to Lucide.Droplets, "fan" to Lucide.Fan, "power" to Lucide.Power, "flash" to Lucide.Zap,
        "lightning" to Lucide.Zap, "plug" to Lucide.PlugZap, "socket" to Lucide.PlugZap, "cctv" to Lucide.Video, "camera" to Lucide.Camera,
        "video" to Lucide.Video, "cast" to Lucide.Tv, "tv" to Lucide.Tv, "television" to Lucide.Tv, "speaker" to Lucide.Volume2, "music" to Lucide.Volume2,
        "lock" to Lucide.Lock, "shield" to Lucide.Shield, "alarm" to Lucide.ShieldAlert, "blinds" to Lucide.Blinds, "curtain" to Lucide.Blinds,
        "window-shutter" to Lucide.Blinds, "garage" to Lucide.Blinds, "weather" to Lucide.CloudSun, "sun" to Lucide.Sun, "moon" to Lucide.Moon,
        "sofa" to Lucide.House, "home" to Lucide.House, "house" to Lucide.House, "bed" to Lucide.Moon, "silverware" to Lucide.House, "stove" to Lucide.House,
        "calendar" to Lucide.Calendar, "clock" to Lucide.Clock, "timer" to Lucide.Timer, "robot" to Lucide.Bot, "script" to Lucide.ScrollText,
        "palette" to Lucide.Sparkles, "scene" to Lucide.Sparkles, "map" to Lucide.MapPin, "motion" to Lucide.Activity, "run" to Lucide.Activity,
        "gauge" to Lucide.Gauge, "chart" to Lucide.ChartLine, "battery" to Lucide.Battery, "wifi" to Lucide.Wifi, "leaf" to Lucide.Leaf,
        "counter" to Lucide.Hash, "numeric" to Lucide.Hash, "toggle" to Lucide.ToggleRight, "gesture-tap" to Lucide.MousePointerClick,
        "button" to Lucide.MousePointerClick, "text" to Lucide.Type, "form" to Lucide.Type, "dashboard" to Lucide.LayoutDashboard,
        "view" to Lucide.LayoutGrid, "cog" to Lucide.Settings, "tools" to Lucide.Wrench, "monitor" to Lucide.Monitor, "cellphone" to Lucide.Smartphone,
        "door" to Lucide.Square, "account" to Lucide.CircleDot,
    )
}

private val DEVICE_CLASS: Map<String, ImageVector> by lazy {
    mapOf(
        "temperature" to Lucide.Thermometer, "humidity" to Lucide.Droplets, "power" to Lucide.Zap, "energy" to Lucide.Zap,
        "battery" to Lucide.Battery, "motion" to Lucide.Activity, "occupancy" to Lucide.Activity, "door" to Lucide.Square,
        "window" to Lucide.Square, "illuminance" to Lucide.Sun, "voltage" to Lucide.Zap, "current" to Lucide.Zap,
    )
}

private val DOMAIN_ICON: Map<String?, ImageVector> by lazy {
    mapOf(
        "light" to Lucide.Lightbulb, "switch" to Lucide.ToggleRight, "fan" to Lucide.Fan, "climate" to Lucide.Thermometer,
        "sensor" to Lucide.Gauge, "binary_sensor" to Lucide.Activity, "camera" to Lucide.Video, "media_player" to Lucide.Tv,
        "lock" to Lucide.Lock, "cover" to Lucide.Blinds, "weather" to Lucide.CloudSun, "scene" to Lucide.Sparkles, "script" to Lucide.ScrollText,
        "automation" to Lucide.Workflow, "input_boolean" to Lucide.ToggleRight, "input_number" to Lucide.SlidersHorizontal,
        "input_select" to Lucide.ListOrdered, "input_text" to Lucide.Type, "input_datetime" to Lucide.Calendar, "input_button" to Lucide.MousePointerClick,
        "button" to Lucide.MousePointerClick, "counter" to Lucide.Hash, "timer" to Lucide.Timer, "schedule" to Lucide.Clock, "calendar" to Lucide.Calendar,
        "person" to Lucide.CircleDot, "device_tracker" to Lucide.MapPin, "zone" to Lucide.MapPin, "sun" to Lucide.Sun, "update" to Lucide.Download,
        "siren" to Lucide.ShieldAlert, "alarm_control_panel" to Lucide.Shield, "vacuum" to Lucide.Bot, "number" to Lucide.SlidersHorizontal,
        "select" to Lucide.ListOrdered, "text" to Lucide.Type, "event" to Lucide.Zap, "water_heater" to Lucide.Thermometer, "humidifier" to Lucide.Droplets,
        "valve" to Lucide.Droplets, "lawn_mower" to Lucide.Leaf, "image" to Lucide.Image, "date" to Lucide.Calendar, "time" to Lucide.Clock, "datetime" to Lucide.Calendar, "todo" to Lucide.ListOrdered,
    )
}
