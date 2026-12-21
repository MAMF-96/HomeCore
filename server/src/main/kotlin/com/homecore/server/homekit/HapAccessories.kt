package com.homecore.server.homekit

import com.homecore.smarthome.entity.EntityState
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put
import kotlin.math.roundToInt

/** Reads an entity's state and calls its services; the bridge hands its own runtime in. */
interface HapEntities {
    fun state(entityId: String): EntityState?
    suspend fun call(domain: String, service: String, data: JsonObject, entityId: String): Result<Unit>
}

/** One characteristic of a service: its HAP type, format, permissions, read and (optional) write. */
class HapCharSpec(
    val type: String,
    val format: String,
    val perms: List<String>,
    val props: Map<String, JsonElement> = emptyMap(),
    val read: (() -> JsonElement?)? = null,
    val write: (suspend (JsonElement) -> Unit)? = null,
)

class HapServiceSpec(val type: String, val chars: List<HapCharSpec>, val primary: Boolean = false)

/** An accessory built from one HomeCore entity: category, name and services. */
class HapAccessorySpec(val entityId: String, val category: Int, val name: String, val services: List<HapServiceSpec>)

/**
 * HomeCore entities → HAP accessories (HAP R2, section 8). Mapping: switch → Switch, light → Lightbulb (on, brightness, colour
 * temperature), lock → LockMechanism, cover → WindowCovering, climate → Thermostat, binary_sensor motion → MotionSensor,
 * binary_sensor door → ContactSensor, sensor temperature / humidity → TemperatureSensor / HumiditySensor. Hue and saturation
 * are not exposed.
 */
object HapAccessories {
    const val CATEGORY_BRIDGE = 2
    const val CATEGORY_OUTLET_OR_SWITCH = 8
    const val CATEGORY_LIGHTBULB = 5
    const val CATEGORY_LOCK = 6
    const val CATEGORY_THERMOSTAT = 9
    const val CATEGORY_SENSOR = 10
    const val CATEGORY_WINDOW_COVERING = 14

    /** Entity domains (and binary sensor classes) the bridge can expose. */
    val SUPPORTED: Set<String> = setOf("switch", "light", "lock", "cover", "climate", "binary_sensor", "sensor")

    fun spec(entityId: String, entities: HapEntities): HapAccessorySpec? {
        val domain = entityId.substringBefore('.')
        val name = entities.state(entityId)?.attributes?.let { (it["friendly_name"] as? JsonPrimitive)?.content } ?: entityId
        return when (domain) {
            "switch" -> HapAccessorySpec(entityId, CATEGORY_OUTLET_OR_SWITCH, name, listOf(HapServiceSpec(SWITCH, listOf(
                onChar(entityId, entities, "switch", emptyMap()),
            ), primary = true)))
            "light" -> HapAccessorySpec(entityId, CATEGORY_LIGHTBULB, name, listOf(HapServiceSpec(LIGHTBULB, listOf(
                onChar(entityId, entities, "light", emptyMap()),
                HapCharSpec(BRIGHTNESS, "int", listOf("pr", "pw", "ev"), mapOf("minValue" to n(0), "maxValue" to n(100), "minStep" to n(1), "unit" to s("percentage")),
                    read = { brightnessPct(entities.state(entityId)) },
                    write = { v -> entities.call("light", "turn_on", buildJsonObject { put("brightness_pct", v.num()) }, entityId).getOrThrow() }),
                HapCharSpec(COLOR_TEMPERATURE, "uint32", listOf("pr", "pw", "ev"), mapOf("minValue" to n(140), "maxValue" to n(500), "unit" to s("arcdegrees")),
                    read = { miredsOf(entities.state(entityId)) },
                    write = { v -> entities.call("light", "turn_on", buildJsonObject { put("color_temp_kelvin", (1_000_000 / v.num().coerceAtLeast(1.0)).roundToInt()) }, entityId).getOrThrow() }),
            ), primary = true)))
            "lock" -> HapAccessorySpec(entityId, CATEGORY_LOCK, name, listOf(HapServiceSpec(LOCK_MECHANISM, listOf(
                HapCharSpec(LOCK_CURRENT, "uint8", listOf("pr", "ev"), mapOf("minValue" to n(0), "maxValue" to n(3)),
                    read = { n(lockCurrent(entities.state(entityId))) }),
                HapCharSpec(LOCK_TARGET, "uint8", listOf("pr", "pw", "ev"), mapOf("minValue" to n(0), "maxValue" to n(1)),
                    read = { n(if (entities.state(entityId)?.state == "locked") 1 else 0) },
                    write = { v -> entities.call("lock", if (v.num() == 1.0) "lock" else "unlock", JsonObject(emptyMap()), entityId).getOrThrow() }),
            ), primary = true)))
            "cover" -> HapAccessorySpec(entityId, CATEGORY_WINDOW_COVERING, name, listOf(HapServiceSpec(WINDOW_COVERING, listOf(
                HapCharSpec(CURRENT_POSITION, "uint8", listOf("pr", "ev"), mapOf("minValue" to n(0), "maxValue" to n(100), "unit" to s("percentage")),
                    read = { n(coverPosition(entities.state(entityId))) }),
                HapCharSpec(TARGET_POSITION, "uint8", listOf("pr", "pw", "ev"), mapOf("minValue" to n(0), "maxValue" to n(100), "unit" to s("percentage")),
                    read = { n(coverPosition(entities.state(entityId))) },
                    write = { v -> entities.call("cover", "set_cover_position", buildJsonObject { put("position", v.num().roundToInt()) }, entityId).getOrThrow() }),
                HapCharSpec(POSITION_STATE, "uint8", listOf("pr", "ev"), mapOf("minValue" to n(0), "maxValue" to n(2)), read = { n(2) }),
            ), primary = true)))
            "climate" -> HapAccessorySpec(entityId, CATEGORY_THERMOSTAT, name, listOf(HapServiceSpec(THERMOSTAT, listOf(
                HapCharSpec(CURRENT_HEATING, "uint8", listOf("pr", "ev"), mapOf("minValue" to n(0), "maxValue" to n(2)),
                    read = { n(currentHeating(entities.state(entityId))) }),
                HapCharSpec(TARGET_HEATING, "uint8", listOf("pr", "pw", "ev"), mapOf("minValue" to n(0), "maxValue" to n(3)),
                    read = { n(targetHeating(entities.state(entityId))) },
                    write = { v -> entities.call("climate", "set_hvac_mode", buildJsonObject { put("hvac_mode", HVAC_OF_TARGET[v.num().roundToInt()] ?: "off") }, entityId).getOrThrow() }),
                HapCharSpec(CURRENT_TEMPERATURE, "float", listOf("pr", "ev"), mapOf("minValue" to n(-40), "maxValue" to n(100), "unit" to s("celsius")),
                    read = { attr(entities.state(entityId), "current_temperature")?.let { JsonPrimitive(it) } }),
                HapCharSpec(TARGET_TEMPERATURE, "float", listOf("pr", "pw", "ev"), mapOf("minValue" to n(10), "maxValue" to n(38), "minStep" to n(0.5), "unit" to s("celsius")),
                    read = { attr(entities.state(entityId), "temperature")?.let { JsonPrimitive(it) } ?: JsonPrimitive(21.0) },
                    write = { v -> entities.call("climate", "set_temperature", buildJsonObject { put("temperature", v.num()) }, entityId).getOrThrow() }),
                HapCharSpec(DISPLAY_UNITS, "uint8", listOf("pr", "ev"), mapOf("minValue" to n(0), "maxValue" to n(1)), read = { n(0) }),
            ), primary = true)))
            "binary_sensor" -> {
                val dc = entities.state(entityId)?.attributes?.let { (it["device_class"] as? JsonPrimitive)?.content }
                when (dc) {
                    "door", "window" -> HapAccessorySpec(entityId, CATEGORY_SENSOR, name, listOf(HapServiceSpec(CONTACT_SENSOR, listOf(
                        HapCharSpec(CONTACT_STATE, "uint8", listOf("pr", "ev"), mapOf("minValue" to n(0), "maxValue" to n(1)),
                            read = { n(if (entities.state(entityId)?.state == "on") 1 else 0) }),
                    ), primary = true)))
                    else -> HapAccessorySpec(entityId, CATEGORY_SENSOR, name, listOf(HapServiceSpec(MOTION_SENSOR, listOf(
                        HapCharSpec(MOTION_DETECTED, "bool", listOf("pr", "ev"), read = { JsonPrimitive(entities.state(entityId)?.state == "on") }),
                    ), primary = true)))
                }
            }
            "sensor" -> when ((entities.state(entityId)?.attributes?.get("device_class") as? JsonPrimitive)?.content) {
                "temperature" -> HapAccessorySpec(entityId, CATEGORY_SENSOR, name, listOf(HapServiceSpec(TEMPERATURE_SENSOR, listOf(
                    HapCharSpec(CURRENT_TEMPERATURE, "float", listOf("pr", "ev"), mapOf("minValue" to n(-100), "maxValue" to n(100), "unit" to s("celsius")),
                        read = { entities.state(entityId)?.state?.toDoubleOrNull()?.let { JsonPrimitive(it) } }),
                ), primary = true)))
                "humidity" -> HapAccessorySpec(entityId, CATEGORY_SENSOR, name, listOf(HapServiceSpec(HUMIDITY_SENSOR, listOf(
                    HapCharSpec(CURRENT_HUMIDITY, "uint8", listOf("pr", "ev"), mapOf("minValue" to n(0), "maxValue" to n(100), "unit" to s("percentage")),
                        read = { entities.state(entityId)?.state?.toDoubleOrNull()?.let { n(it.roundToInt()) } }),
                ), primary = true)))
                else -> null
            }
            else -> null
        }
    }

    private fun onChar(entityId: String, entities: HapEntities, domain: String, extra: Map<String, JsonElement>) = HapCharSpec(
        ON, "bool", listOf("pr", "pw", "ev"), extra,
        read = { JsonPrimitive(entities.state(entityId)?.state == "on") },
        write = { v ->
            val service = if (v.isOn()) "turn_on" else "turn_off"
            entities.call(domain, service, JsonObject(emptyMap()), entityId).getOrThrow()
        },
    )

    private fun JsonElement.isOn(): Boolean = (this as? JsonPrimitive)?.booleanOrNull ?: ((this as? JsonPrimitive)?.doubleOrNull?.let { it != 0.0 } ?: false)

    private fun JsonElement.num(): Double = (this as? JsonPrimitive)?.doubleOrNull ?: (this as? JsonPrimitive)?.booleanOrNull?.let { if (it) 1.0 else 0.0 } ?: 0.0

    private fun n(v: Number): JsonPrimitive = JsonPrimitive(v)
    private fun s(v: String): JsonPrimitive = JsonPrimitive(v)

    private fun attr(state: EntityState?, key: String): Double? = (state?.attributes?.get(key) as? JsonPrimitive)?.doubleOrNull

    private fun brightnessPct(state: EntityState?): JsonPrimitive? {
        if (state == null) return null
        if (state.state != "on") return JsonPrimitive(0)
        val b = attr(state, "brightness") ?: return JsonPrimitive(100)
        return JsonPrimitive((b * 100 / 255).roundToInt().coerceIn(0, 100))
    }

    private fun miredsOf(state: EntityState?): JsonPrimitive? {
        val k = attr(state, "color_temp_kelvin") ?: return null
        return JsonPrimitive((1_000_000 / k.coerceAtLeast(1.0)).roundToInt().coerceIn(140, 500))
    }

    private fun lockCurrent(state: EntityState?): Int = when (state?.state) {
        "locked" -> 1
        "unlocked" -> 0
        "jammed" -> 2
        else -> 3
    }

    private fun coverPosition(state: EntityState?): Int {
        val p = attr(state, "current_position")
        return p?.roundToInt()?.coerceIn(0, 100) ?: if (state?.state == "open") 100 else 0
    }

    private fun targetHeating(state: EntityState?): Int = when (state?.state) {
        "heat" -> 1
        "cool" -> 2
        "heat_cool" -> 3
        else -> 0
    }

    private fun currentHeating(state: EntityState?): Int = when (state?.state) {
        "heat" -> 1
        "cool" -> 2
        else -> 0
    }

    private val HVAC_OF_TARGET = mapOf(0 to "off", 1 to "heat", 2 to "cool", 3 to "heat_cool")

    const val SWITCH = "49"
    const val LIGHTBULB = "43"
    const val LOCK_MECHANISM = "45"
    const val WINDOW_COVERING = "8C"
    const val THERMOSTAT = "4A"
    const val MOTION_SENSOR = "85"
    const val CONTACT_SENSOR = "80"
    const val TEMPERATURE_SENSOR = "8A"
    const val HUMIDITY_SENSOR = "82"
    const val ON = "25"
    const val BRIGHTNESS = "8"
    const val COLOR_TEMPERATURE = "CE"
    const val LOCK_CURRENT = "1D"
    const val LOCK_TARGET = "1E"
    const val CURRENT_POSITION = "6D"
    const val TARGET_POSITION = "7C"
    const val POSITION_STATE = "72"
    const val CURRENT_HEATING = "0F"
    const val TARGET_HEATING = "33"
    const val CURRENT_TEMPERATURE = "11"
    const val TARGET_TEMPERATURE = "35"
    const val DISPLAY_UNITS = "36"
    const val CURRENT_HUMIDITY = "10"
    const val MOTION_DETECTED = "22"
    const val CONTACT_STATE = "6A"
}

/** Validation of characteristic write values against the format and limits a characteristic advertises. Anything unknown fails. */
object HapValues {
    fun valid(format: String, props: Map<String, JsonElement>, value: JsonElement): Boolean {
        val p = value as? JsonPrimitive ?: return false
        if (p is kotlinx.serialization.json.JsonNull) return false
        return when (format) {
            "bool" -> !p.isString && (p.booleanOrNull != null || p.content == "0" || p.content == "1")
            "string" -> p.isString && p.content.length <= 64
            "int", "uint8", "uint16", "uint32" -> {
                if (p.isString) return false
                val d = p.content.toDoubleOrNull()?.takeIf { it.isFinite() && it == Math.floor(it) } ?: return false
                val (lo, hi) = bounds(format, props)
                if (d < lo || d > hi) return false
                val step = props["minStep"]?.let { (it as? JsonPrimitive)?.doubleOrNull }
                step == null || step <= 1.0 || ((d - lo) % step) == 0.0
            }
            "float" -> {
                if (p.isString) return false
                val d = p.content.toDoubleOrNull()?.takeIf { it.isFinite() } ?: return false
                val (lo, hi) = bounds(format, props)
                d in lo..hi
            }
            else -> false
        }
    }

    private fun bounds(format: String, props: Map<String, JsonElement>): Pair<Double, Double> {
        val (dlo, dhi) = when (format) {
            "uint8" -> 0.0 to 255.0
            "uint16" -> 0.0 to 65535.0
            "uint32" -> 0.0 to 4294967295.0
            "int" -> -2147483648.0 to 2147483647.0
            else -> -1.0e9 to 1.0e9
        }
        val lo = (props["minValue"] as? JsonPrimitive)?.doubleOrNull ?: dlo
        val hi = (props["maxValue"] as? JsonPrimitive)?.doubleOrNull ?: dhi
        return maxOf(lo, dlo) to minOf(hi, dhi)
    }
}
