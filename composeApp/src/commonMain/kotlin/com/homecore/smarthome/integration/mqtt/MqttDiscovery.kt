package com.homecore.smarthome.integration.mqtt

import com.homecore.smarthome.integration.arr
import com.homecore.smarthome.integration.int
import com.homecore.smarthome.integration.obj
import com.homecore.smarthome.integration.str
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive

internal val looseJson = Json { ignoreUnknownKeys = true; isLenient = true }

fun parseJsonOrNull(s: String): JsonElement? = runCatching { looseJson.parseToJsonElement(s) }.getOrNull()

/**
 * Evaluates the common subset of Home Assistant value templates used by real devices:
 * `{{ value }}`, `{{ value_json.a.b }}`, `{{ value_json['a'] }}`, with trailing filters (`| float`, `| round(1)`) ignored.
 * Returns null for templates it cannot evaluate, so callers can fall back.
 */
object ValueTemplate {
    fun render(template: String?, payload: String): String? {
        if (template.isNullOrBlank()) return payload
        val expr = Regex("""\{\{(.*?)\}\}""").find(template)?.groupValues?.get(1)?.substringBefore('|')?.trim() ?: return null
        if (expr == "value") return payload
        if (!expr.startsWith("value_json")) return null
        val path = Regex("""\.([A-Za-z0-9_]+)|\[['"]([^'"]+)['"]\]""").findAll(expr.removePrefix("value_json"))
            .map { it.groupValues[1].ifEmpty { it.groupValues[2] } }.toList()
        var node: JsonElement? = parseJsonOrNull(payload) ?: return null
        for (p in path) node = (node as? JsonObject)?.get(p) ?: return null
        return when (node) {
            is JsonPrimitive -> if (node is JsonNull) null else node.content
            null -> null
            else -> node.toString()
        }
    }
}

/** Home Assistant MQTT discovery abbreviations (the subset relevant to lights, switches, sensors, climate). */
private val ABBREVIATIONS = mapOf(
    "avty" to "availability", "avty_t" to "availability_topic", "bri_cmd_t" to "brightness_command_topic",
    "bri_scl" to "brightness_scale", "bri_stat_t" to "brightness_state_topic", "bri_val_tpl" to "brightness_value_template",
    "clr_temp_cmd_t" to "color_temp_command_topic", "clr_temp_stat_t" to "color_temp_state_topic",
    "clr_temp_val_tpl" to "color_temp_value_template", "cmd_t" to "command_topic", "curr_temp_t" to "current_temperature_topic",
    "curr_temp_tpl" to "current_temperature_template", "dev" to "device", "dev_cla" to "device_class",
    "mode_cmd_t" to "mode_command_topic", "mode_stat_t" to "mode_state_topic", "mode_stat_tpl" to "mode_state_template",
    "pl_avail" to "payload_available", "pl_not_avail" to "payload_not_available", "pl_off" to "payload_off",
    "pl_on" to "payload_on", "stat_off" to "state_off", "stat_on" to "state_on", "stat_t" to "state_topic",
    "stat_val_tpl" to "state_value_template", "temp_cmd_t" to "temperature_command_topic",
    "temp_stat_t" to "temperature_state_topic", "temp_stat_tpl" to "temperature_state_template", "uniq_id" to "unique_id",
    "unit_of_meas" to "unit_of_measurement", "val_tpl" to "value_template", "sup_clrm" to "supported_color_modes",
    "rgb_cmd_t" to "rgb_command_topic", "rgb_stat_t" to "rgb_state_topic", "ids" to "identifiers", "mf" to "manufacturer",
    "mdl" to "model", "t" to "topic", "obj_id" to "object_id", "max_temp" to "max_temp", "min_temp" to "min_temp",
)

/** A normalised `homeassistant/<component>/[<node>/]<object>/config` announcement. */
data class DiscoveryEntity(
    val component: String,
    val uniqueId: String,
    val name: String,
    val deviceKey: String,
    val deviceName: String?,
    val raw: JsonObject,
) {
    fun s(key: String): String? = raw.str(key)
    val stateTopic get() = s("state_topic")
    val commandTopic get() = s("command_topic")
    val deviceClass get() = s("device_class")
    val isJsonSchema get() = s("schema") == "json"
    val availabilityTopic: String?
        get() = s("availability_topic") ?: (raw["availability"] as? JsonArray)?.firstOrNull()?.str("topic")
}

object DiscoveryParser {
    val SUPPORTED = setOf("light", "switch", "sensor", "climate", "binary_sensor")

    fun parse(topic: String, payload: String, prefix: String): DiscoveryEntity? {
        if (payload.isBlank()) return null
        val parts = topic.removePrefix("$prefix/").split('/')
        if (parts.size !in 3..4 || parts.last() != "config") return null
        val component = parts[0]
        if (component !in SUPPORTED) return null
        val obj = parseJsonOrNull(payload) as? JsonObject ?: return null
        val expanded = expand(obj)
        val base = expanded.str("~")
        val cfg = if (base == null) expanded else JsonObject(expanded.mapValues { (_, v) -> tilde(v, base) })
        val objectId = parts[parts.size - 2]
        val device = cfg["device"] as? JsonObject
        val deviceKey = (device?.get("identifiers") as? JsonArray)?.firstOrNull()?.jsonPrimitive?.content
            ?: device?.str("identifiers") ?: (if (parts.size == 4) parts[1] else objectId)
        val entityName = cfg.str("name")
        val devName = device?.str("name")
        val name = when {
            entityName.isNullOrBlank() -> devName ?: com.homecore.smarthome.integration.prettify(objectId)
            devName != null && component in setOf("light", "switch", "climate") && !entityName.contains(devName) -> "$devName $entityName"
            else -> entityName
        }
        return DiscoveryEntity(component, cfg.str("unique_id") ?: "${component}_${parts.dropLast(1).drop(1).joinToString("_")}", name, deviceKey, devName, cfg)
    }

    private fun expand(o: JsonObject): JsonObject = JsonObject(o.entries.associate { (k, v) ->
        val key = ABBREVIATIONS[k] ?: k
        key to when (v) {
            is JsonObject -> expand(v)
            is JsonArray -> JsonArray(v.map { if (it is JsonObject) expand(it) else it })
            else -> v
        }
    })

    private fun tilde(v: JsonElement, base: String): JsonElement = when {
        v is JsonPrimitive && v.isString && v.content.startsWith("~") -> JsonPrimitive(base + v.content.drop(1))
        v is JsonPrimitive && v.isString && v.content.endsWith("~") -> JsonPrimitive(v.content.dropLast(1) + base)
        v is JsonArray -> JsonArray(v.map { e -> if (e is JsonObject) JsonObject(e.mapValues { tilde(it.value, base) }) else e })
        else -> v
    }
}

/** A Zigbee2MQTT device, derived from `zigbee2mqtt/bridge/devices` and its `definition.exposes`. */
data class Z2mDevice(
    val friendlyName: String,
    val ieee: String,
    val kind: Kind,
    val model: String?,
    val brightnessMax: Int = 254,
    val hasColorTemp: Boolean = false,
    val hasColor: Boolean = false,
    val numeric: Set<String> = emptySet(),
    val setpointProperty: String? = null,
    val systemModes: List<String> = emptyList(),
) {
    enum class Kind { LIGHT, SWITCH, CLIMATE, SENSOR }
}

object Z2mParser {
    fun parseDevices(payload: String): List<Z2mDevice> {
        val list = parseJsonOrNull(payload) as? JsonArray ?: return emptyList()
        return list.mapNotNull { d ->
            if (d.str("type") == "Coordinator") return@mapNotNull null
            val name = d.str("friendly_name") ?: return@mapNotNull null
            val def = d.obj("definition") ?: return@mapNotNull null
            val exposes = def.arr("exposes") ?: return@mapNotNull null
            val types = exposes.mapNotNull { it.str("type") }.toSet()
            val features = exposes.flatMap { e -> e.arr("features")?.toList().orEmpty() }
            val allProps = (exposes + features).mapNotNull { it.str("property") }.toSet()
            val numeric = (exposes + features).filter { it.str("type") == "numeric" }.mapNotNull { it.str("property") }.toSet()
            val kind = when {
                "light" in types -> Z2mDevice.Kind.LIGHT
                "climate" in types -> Z2mDevice.Kind.CLIMATE
                "switch" in types -> Z2mDevice.Kind.SWITCH
                numeric.any { it in setOf("temperature", "humidity", "battery", "illuminance", "power") } -> Z2mDevice.Kind.SENSOR
                else -> return@mapNotNull null
            }
            Z2mDevice(
                friendlyName = name,
                ieee = d.str("ieee_address") ?: name,
                kind = kind,
                model = def.str("model"),
                brightnessMax = features.firstOrNull { it.str("property") == "brightness" }?.int("value_max") ?: 254,
                hasColorTemp = "color_temp" in allProps,
                hasColor = "color" in allProps,
                numeric = numeric,
                setpointProperty = listOf("occupied_heating_setpoint", "current_heating_setpoint", "occupied_cooling_setpoint")
                    .firstOrNull { it in allProps },
                systemModes = features.firstOrNull { it.str("property") == "system_mode" }?.arr("values")
                    ?.map { it.jsonPrimitive.content }.orEmpty(),
            )
        }
    }
}

/** Tasmota's native discovery (`tasmota/discovery/<mac>/config`), used when SetOption19 (HA discovery) is off. */
data class TasmotaNode(
    val mac: String,
    val name: String,
    val topic: String,
    val fullTopic: String,
    val relays: List<Int>,
    val lightSubtype: Int,
    val ip: String?,
) {
    fun topicFor(prefix: String) = fullTopic.replace("%prefix%", prefix).replace("%topic%", topic).trimEnd('/')
}

object TasmotaDiscoveryParser {
    fun parse(payload: String): TasmotaNode? {
        val o = parseJsonOrNull(payload) as? JsonObject ?: return null
        val topic = o.str("t") ?: return null
        val friendly = (o["fn"] as? JsonArray)?.firstOrNull()?.let { (it as? JsonPrimitive)?.takeIf { p -> p !is JsonNull }?.content }
        return TasmotaNode(
            mac = o.str("mac") ?: topic,
            name = friendly ?: o.str("dn") ?: topic,
            topic = topic,
            fullTopic = o.str("ft") ?: "%prefix%/%topic%/",
            relays = (o["rl"] as? JsonArray)?.map { it.jsonPrimitive.content.toIntOrNull() ?: 0 }.orEmpty(),
            lightSubtype = o.int("lt_st") ?: 0,
            ip = o.str("ip"),
        )
    }
}

/** Finds a value anywhere in a Tasmota SENSOR payload, e.g. `{"AM2301":{"Temperature":21.4}}`. */
fun findNumber(e: JsonElement?, key: String): Double? = when (e) {
    is JsonObject -> e[key]?.let { (it as? JsonPrimitive)?.content?.toDoubleOrNull() } ?: e.values.firstNotNullOfOrNull { findNumber(it, key) }
    else -> null
}
