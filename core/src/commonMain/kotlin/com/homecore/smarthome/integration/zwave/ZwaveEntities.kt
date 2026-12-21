package com.homecore.smarthome.integration.zwave

import com.homecore.smarthome.entity.States
import com.homecore.smarthome.integration.entity.DeviceSpec
import com.homecore.smarthome.integration.entity.EntitySpec
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put
import com.homecore.smarthome.integration.entity.formatReading
import com.homecore.smarthome.integration.entity.round1
import kotlin.math.roundToInt

/** What a service call on a Z-Wave entity writes. Keyed in [ZwaveEntities.Built.actions] by `"<device local id>#<entity key>"`. */
sealed interface ZwaveAction {
    val nodeId: Int

    /** Binary Switch: writes `true` / `false`. */
    data class Binary(override val nodeId: Int, val target: ZwaveValueId) : ZwaveAction

    /** Multilevel Switch (light): writes 0..99; optional Color Switch components (red, green, blue). */
    data class Level(override val nodeId: Int, val target: ZwaveValueId, val color: Map<Int, ZwaveValueId>) : ZwaveAction

    /** Door Lock: writes [LOCK_SECURED] / [LOCK_UNSECURED] to `targetMode`. */
    data class Lock(override val nodeId: Int, val target: ZwaveValueId) : ZwaveAction

    /** Thermostat: mode and the two setpoints (heating = setpoint key 1, cooling = key 2). */
    data class Climate(override val nodeId: Int, val mode: ZwaveValueId?, val heat: ZwaveValueId?, val cool: ZwaveValueId?) : ZwaveAction
}

/**
 * Z-Wave nodes → devices and entities (docs/INTEGRATIONS.md, "Z-Wave JS"). Mapping by command class, per endpoint:
 * Multilevel Switch → `light` (Color Switch adds rgb), Binary Switch → `switch`, Door Lock → `lock`, Thermostat → `climate`,
 * Multilevel Sensor → `sensor` (temperature, humidity, illuminance, power, voltage, current, energy), Binary Sensor →
 * `binary_sensor` (motion, door, moisture, smoke), Meter → `sensor`, Battery → `sensor` (battery).
 */
object ZwaveEntities {
    class Built(val specs: List<DeviceSpec>, val actions: Map<String, ZwaveAction>)

    fun build(nodes: Collection<ZwaveNode>): Built {
        val specs = ArrayList<DeviceSpec>()
        val actions = LinkedHashMap<String, ZwaveAction>()
        for (node in nodes.sortedBy { it.nodeId }) {
            val localId = "node-${node.nodeId}"
            val entities = ArrayList<EntitySpec>()
            val available = !node.isDead
            var legacy: String? = null
            for (ep in node.values.values.map { it.id.endpoint }.distinct().sorted()) {
                val sfx = if (ep == 0) "" else "-$ep"
                val nameSuffix = if (ep == 0) null else "endpoint $ep"
                fun entity(key: String, domain: String, state: String, attrs: JsonObject = JsonObject(emptyMap()), unit: String? = null, deviceClass: String? = null, suffix: String? = nameSuffix) {
                    entities += EntitySpec(key = key, domain = domain, state = if (available) state else States.UNAVAILABLE, attributes = attrs, nameSuffix = suffix, unit = unit, deviceClass = deviceClass)
                }
                fun act(key: String, action: ZwaveAction) { actions["$localId#$key"] = action }

                val main = "main$sfx"
                val levelValue = node.value(ZwaveProtocol.CC_MULTILEVEL_SWITCH, ep, "currentValue")
                val binaryValue = node.value(ZwaveProtocol.CC_BINARY_SWITCH, ep, "currentValue")
                if (levelValue != null || node.valuesOf(ZwaveProtocol.CC_MULTILEVEL_SWITCH, ep).isNotEmpty()) {
                    val level = levelValue.asNum()
                    val colors = listOf(ZwaveProtocol.COLOR_RED, ZwaveProtocol.COLOR_GREEN, ZwaveProtocol.COLOR_BLUE)
                    val rgb = colors.map { node.value(ZwaveProtocol.CC_COLOR_SWITCH, ep, "currentColor", it.toString()).asNum()?.roundToInt()?.coerceIn(0, 255) }
                    val attrs = buildJsonObject {
                        if (level != null) put("brightness", (level * 255 / 99).roundToInt().coerceIn(0, 255))
                        if (rgb.all { it != null }) put("rgb_color", kotlinx.serialization.json.JsonArray(rgb.map { JsonPrimitive(it!!) }))
                        put("supported_color_modes", kotlinx.serialization.json.JsonArray(listOf(JsonPrimitive(if (rgb.all { it != null }) "rgb" else "brightness"))))
                    }
                    entity(main, "light", if (level == null) States.UNKNOWN else if (level > 0) States.ON else States.OFF, attrs)
                    val target = node.target(ZwaveProtocol.CC_MULTILEVEL_SWITCH, ep, "targetValue", "currentValue")
                    if (target != null) {
                        val colorTargets = colors.mapNotNull { k ->
                            node.target(ZwaveProtocol.CC_COLOR_SWITCH, ep, "targetColor", "currentColor", k.toString())?.let { k to it.id }
                        }.toMap()
                        act(main, ZwaveAction.Level(node.nodeId, target.id, colorTargets))
                    }
                    legacy = "LIGHT"
                } else if (binaryValue != null) {
                    entity(main, "switch", stateOf(binaryValue.asBool()))
                    node.target(ZwaveProtocol.CC_BINARY_SWITCH, ep, "targetValue", "currentValue")?.let { act(main, ZwaveAction.Binary(node.nodeId, it.id)) }
                    legacy = legacy ?: "SWITCH"
                }

                node.value(ZwaveProtocol.CC_DOOR_LOCK, ep, "currentMode")?.let { current ->
                    val state = when (current.asNum()?.roundToInt()) {
                        ZwaveProtocol.LOCK_SECURED -> "locked"
                        ZwaveProtocol.LOCK_UNSECURED -> "unlocked"
                        else -> States.UNKNOWN
                    }
                    entity(main, "lock", state)
                    node.target(ZwaveProtocol.CC_DOOR_LOCK, ep, "targetMode", "currentMode")?.let { act(main, ZwaveAction.Lock(node.nodeId, it.id)) }
                }

                if (node.value(ZwaveProtocol.CC_THERMOSTAT_MODE, ep, "mode") != null) {
                    val mode = node.value(ZwaveProtocol.CC_THERMOSTAT_MODE, ep, "mode")?.asNum()?.roundToInt()
                    val hvac = ZwaveProtocol.HVAC_MODES[mode] ?: States.UNKNOWN
                    val heat = node.value(ZwaveProtocol.CC_THERMOSTAT_SETPOINT, ep, "setpoint", "1")
                    val cool = node.value(ZwaveProtocol.CC_THERMOSTAT_SETPOINT, ep, "setpoint", "2")
                    val current = node.valuesOf(ZwaveProtocol.CC_MULTILEVEL_SENSOR, ep).firstOrNull { sensorKind(it.id.property.content) == "temperature" }?.asNum()
                    val target = if (hvac == "cool") cool.asNum() else heat.asNum()
                    val attrs = buildJsonObject {
                        put("hvac_modes", kotlinx.serialization.json.JsonArray(ZwaveProtocol.HVAC_MODES.values.map { JsonPrimitive(it) }))
                        current?.let { put("current_temperature", round1(it)) }
                        target?.let { put("temperature", round1(it)) }
                        put("temperature_unit", "°C")
                    }
                    entity(main, "climate", hvac, attrs)
                    act(main, ZwaveAction.Climate(
                        node.nodeId,
                        node.target(ZwaveProtocol.CC_THERMOSTAT_MODE, ep, "mode", "mode")?.id,
                        node.value(ZwaveProtocol.CC_THERMOSTAT_SETPOINT, ep, "setpoint", "1")?.takeIf { it.writeable }?.id,
                        node.value(ZwaveProtocol.CC_THERMOSTAT_SETPOINT, ep, "setpoint", "2")?.takeIf { it.writeable }?.id,
                    ))
                    legacy = legacy ?: "AC"
                }

                // Sensors: one entity per reading, keyed by its property (sensor type) and endpoint.
                val seenSensors = HashSet<String>()
                for (v in node.valuesOf(ZwaveProtocol.CC_MULTILEVEL_SENSOR, ep)) {
                    val num = v.asNum() ?: continue
                    if (!v.readable || v.id.propertyKey?.content.equals("Fahrenheit", ignoreCase = true)) continue
                    val prop = v.id.property.content
                    if (!seenSensors.add(prop)) continue
                    val kind = sensorKind(prop)
                    val unit = v.unit ?: UNIT_OF[kind]
                    val label = v.label ?: prop
                    entity("sensor-${slug(prop)}$sfx", "sensor", formatReading(num), unit = unit, deviceClass = kind, suffix = label)
                    legacy = legacy ?: "SENSOR"
                }
                for (v in node.valuesOf(ZwaveProtocol.CC_BINARY_SENSOR, ep)) {
                    val on = v.asBool() ?: continue
                    val prop = v.id.property.content
                    if (!seenSensors.add("binary:$prop")) continue
                    entity("binary-${slug(prop)}$sfx", "binary_sensor", stateOf(on), deviceClass = binaryKind(prop), suffix = v.label ?: prop)
                    legacy = legacy ?: "SENSOR"
                }
                for (v in node.valuesOf(ZwaveProtocol.CC_METER, ep)) {
                    val num = v.asNum() ?: continue
                    val prop = v.id.property.content + (v.id.propertyKey?.content?.let { "-$it" } ?: "")
                    if (!seenSensors.add("meter:$prop")) continue
                    val unit = v.unit
                    val kind = when (unit) { "kWh" -> "energy"; "W" -> "power"; else -> null }
                    entity("meter-${slug(prop)}$sfx", "sensor", formatReading(num), unit = unit, deviceClass = kind, suffix = v.label ?: prop)
                }
                node.value(ZwaveProtocol.CC_BATTERY, ep, "level")?.asNum()?.let { level ->
                    entity("battery$sfx", "sensor", formatReading(level), unit = "%", deviceClass = "battery", suffix = if (ep == 0) "battery" else "endpoint $ep battery")
                }
            }
            if (entities.isEmpty()) continue
            val name = node.name ?: node.model ?: "Z-Wave node ${node.nodeId}"
            specs += DeviceSpec(
                localId = localId, name = name, entities = entities, manufacturer = node.manufacturer, model = node.model,
                swVersion = node.firmware, legacyType = legacy,
            )
        }
        return Built(specs, actions)
    }

    /** Sensor type of a Multilevel Sensor reading, from its property name (zwave-js uses the sensor type's name). */
    internal fun sensorKind(property: String): String? {
        val p = property.lowercase()
        return when {
            "temperature" in p -> "temperature"
            "humidity" in p -> "humidity"
            "illuminance" in p || "luminance" in p -> "illuminance"
            "power" in p -> "power"
            "voltage" in p -> "voltage"
            "current" in p -> "current"
            "energy" in p -> "energy"
            else -> null
        }
    }

    private fun binaryKind(property: String): String? {
        val p = property.lowercase()
        return when {
            "motion" in p -> "motion"
            "door" in p || "window" in p -> "door"
            "water" in p || "leak" in p -> "moisture"
            "smoke" in p -> "smoke"
            else -> null
        }
    }

    private val UNIT_OF = mapOf("temperature" to "°C", "humidity" to "%", "illuminance" to "lx", "power" to "W", "voltage" to "V", "current" to "A", "energy" to "kWh")

    private fun stateOf(on: Boolean?): String = when (on) { null -> States.UNKNOWN; true -> States.ON; false -> States.OFF }


    internal fun slug(raw: String): String = raw.lowercase().map { if (it.isLetterOrDigit()) it else '_' }.joinToString("").trim('_').ifEmpty { "value" }
}

private fun ZwaveValue?.asNum(): Double? {
    val p = this?.value as? JsonPrimitive ?: return null
    return p.doubleOrNull ?: p.booleanOrNull?.let { if (it) 1.0 else 0.0 }
}

private fun ZwaveValue?.asBool(): Boolean? {
    val p = this?.value as? JsonPrimitive ?: return null
    return p.booleanOrNull ?: p.doubleOrNull?.let { it > 0 }
}

