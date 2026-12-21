package com.homecore.smarthome.integration.matter

import com.homecore.smarthome.entity.States
import com.homecore.smarthome.integration.entity.DeviceSpec
import com.homecore.smarthome.integration.entity.EntitySpec
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import com.homecore.smarthome.integration.entity.formatReading
import com.homecore.smarthome.integration.entity.round1
import kotlin.math.roundToInt

/** What a service call on a Matter entity sends. Keyed in [MatterEntities.Built.actions] by `"<device local id>#<entity key>"`. */
sealed interface MatterAction {
    val nodeId: Int
    val endpoint: Int

    /** OnOff cluster: `On`, `Off`, `Toggle`. */
    data class OnOff(override val nodeId: Int, override val endpoint: Int) : MatterAction

    /** A light: OnOff, plus LevelControl (`MoveToLevelWithOnOff`) and ColorControl (`MoveToColorTemperature`) when present. */
    data class Light(override val nodeId: Int, override val endpoint: Int, val level: Boolean, val color: Boolean) : MatterAction

    /** DoorLock cluster: `LockDoor`, `UnlockDoor`. */
    data class Lock(override val nodeId: Int, override val endpoint: Int) : MatterAction

    /** WindowCovering cluster: `UpOrOpen`, `DownOrClose`, `StopMotion`, `GoToLiftPercentage`. */
    data class Cover(override val nodeId: Int, override val endpoint: Int) : MatterAction

    /** Thermostat cluster: `SystemMode` and the occupied setpoints are written as attributes. */
    data class Climate(override val nodeId: Int, override val endpoint: Int) : MatterAction
}

/**
 * Matter nodes → devices and entities (docs/INTEGRATIONS.md, "Matter"). Endpoint 1 is the device's main function; further
 * endpoints get a name suffix. OnOff → `switch`, or `light` with LevelControl / ColorControl; DoorLock → `lock`; WindowCovering →
 * `cover`; Thermostat → `climate`; TemperatureMeasurement, RelativeHumidity → `sensor`; OccupancySensing → `binary_sensor`
 * (motion); BooleanState → `binary_sensor` (door); PowerSource → `sensor` (battery).
 */
object MatterEntities {
    class Built(val specs: List<DeviceSpec>, val actions: Map<String, MatterAction>)

    fun build(nodes: Collection<MatterNode>): Built {
        val specs = ArrayList<DeviceSpec>()
        val actions = LinkedHashMap<String, MatterAction>()
        for (node in nodes.sortedBy { it.nodeId }) {
            val localId = "node-${node.nodeId}"
            val entities = ArrayList<EntitySpec>()
            val available = node.available
            var legacy: String? = null
            fun entity(key: String, domain: String, state: String, attrs: JsonObject = JsonObject(emptyMap()), unit: String? = null, deviceClass: String? = null, suffix: String? = null) {
                entities += EntitySpec(key, domain, if (available) state else States.UNAVAILABLE, attrs, nameSuffix = suffix, unit = unit, deviceClass = deviceClass)
            }
            fun act(key: String, action: MatterAction) { actions["$localId#$key"] = action }

            for (ep in node.endpoints().filter { it > 0 }.sorted()) {
                val sfx = if (ep <= 1) "" else "-$ep"
                val suffix = if (ep <= 1) null else "endpoint $ep"

                if (node.hasCluster(ep, MatterProtocol.CLUSTER_ON_OFF)) {
                    val on = node.flag(ep, MatterProtocol.CLUSTER_ON_OFF, MatterProtocol.ATTR_ON_OFF)
                    val state = on?.let { if (it) States.ON else States.OFF } ?: States.UNKNOWN
                    if (node.hasCluster(ep, MatterProtocol.CLUSTER_LEVEL) || node.hasCluster(ep, MatterProtocol.CLUSTER_COLOR)) {
                        val level = node.number(ep, MatterProtocol.CLUSTER_LEVEL, MatterProtocol.ATTR_LEVEL_CURRENT)
                        val mireds = node.number(ep, MatterProtocol.CLUSTER_COLOR, MatterProtocol.ATTR_COLOR_MIREDS)
                        val attrs = buildJsonObject {
                            level?.let { put("brightness", (it * 255 / 254).roundToInt().coerceIn(0, 255)) }
                            mireds?.takeIf { it > 0 }?.let { put("color_temp_kelvin", (1_000_000 / it).roundToInt()) }
                            put("supported_color_modes", JsonArray(listOf(JsonPrimitive(if (mireds != null) "color_temp" else "brightness"))))
                        }
                        entity("main$sfx", "light", state, attrs, suffix = suffix)
                        act("main$sfx", MatterAction.Light(node.nodeId, ep, level = node.hasCluster(ep, MatterProtocol.CLUSTER_LEVEL), color = node.hasCluster(ep, MatterProtocol.CLUSTER_COLOR)))
                        legacy = "LIGHT"
                    } else {
                        entity("main$sfx", "switch", state, suffix = suffix)
                        act("main$sfx", MatterAction.OnOff(node.nodeId, ep))
                        legacy = legacy ?: "SWITCH"
                    }
                }

                if (node.hasCluster(ep, MatterProtocol.CLUSTER_DOOR_LOCK)) {
                    entity("lock$sfx", "lock", MatterProtocol.lockState(node.number(ep, MatterProtocol.CLUSTER_DOOR_LOCK, MatterProtocol.ATTR_LOCK_STATE)?.roundToInt()), suffix = suffix)
                    act("lock$sfx", MatterAction.Lock(node.nodeId, ep))
                }

                if (node.hasCluster(ep, MatterProtocol.CLUSTER_WINDOW_COVERING)) {
                    // Matter reports the lift as percent closed (0 = open); HA shows the position as percent open.
                    val closed = node.number(ep, MatterProtocol.CLUSTER_WINDOW_COVERING, MatterProtocol.ATTR_COVER_LIFT_100THS)?.div(100)
                    val position = closed?.let { (100 - it).roundToInt().coerceIn(0, 100) }
                    val state = when { position == null -> States.UNKNOWN; position > 0 -> "open"; else -> "closed" }
                    entity("cover$sfx", "cover", state, buildJsonObject { position?.let { put("current_position", it) } }, suffix = suffix)
                    act("cover$sfx", MatterAction.Cover(node.nodeId, ep))
                }

                if (node.hasCluster(ep, MatterProtocol.CLUSTER_THERMOSTAT)) {
                    val mode = node.number(ep, MatterProtocol.CLUSTER_THERMOSTAT, MatterProtocol.ATTR_THERMOSTAT_SYSTEM_MODE)?.roundToInt()
                    val hvac = MatterProtocol.SYSTEM_MODES[mode] ?: States.UNKNOWN
                    val local = node.number(ep, MatterProtocol.CLUSTER_THERMOSTAT, MatterProtocol.ATTR_THERMOSTAT_LOCAL_TEMP)?.div(100)
                    val setpoint = if (hvac == "cool") node.number(ep, MatterProtocol.CLUSTER_THERMOSTAT, MatterProtocol.ATTR_THERMOSTAT_COOL_SETPOINT)
                    else node.number(ep, MatterProtocol.CLUSTER_THERMOSTAT, MatterProtocol.ATTR_THERMOSTAT_HEAT_SETPOINT)
                    val attrs = buildJsonObject {
                        put("hvac_modes", JsonArray(MatterProtocol.SYSTEM_MODES.values.map { JsonPrimitive(it) }))
                        local?.let { put("current_temperature", round1(it)) }
                        setpoint?.let { put("temperature", round1(it / 100)) }
                        put("temperature_unit", "°C")
                    }
                    entity("climate$sfx", "climate", hvac, attrs, suffix = suffix)
                    act("climate$sfx", MatterAction.Climate(node.nodeId, ep))
                    legacy = legacy ?: "AC"
                }

                node.number(ep, MatterProtocol.CLUSTER_TEMPERATURE, MatterProtocol.ATTR_MEASURED_VALUE)?.let {
                    entity("temperature$sfx", "sensor", formatReading(round1(it / 100)), unit = "°C", deviceClass = "temperature", suffix = suffix?.let { s -> "$s temperature" })
                    legacy = legacy ?: "SENSOR"
                }
                node.number(ep, MatterProtocol.CLUSTER_HUMIDITY, MatterProtocol.ATTR_MEASURED_VALUE)?.let {
                    entity("humidity$sfx", "sensor", formatReading(round1(it / 100)), unit = "%", deviceClass = "humidity", suffix = suffix?.let { s -> "$s humidity" })
                    legacy = legacy ?: "SENSOR"
                }
                node.number(ep, MatterProtocol.CLUSTER_OCCUPANCY, MatterProtocol.ATTR_OCCUPANCY)?.let {
                    entity("motion$sfx", "binary_sensor", if (it.toInt() and 1 == 1) States.ON else States.OFF, deviceClass = "motion", suffix = suffix)
                    legacy = legacy ?: "SENSOR"
                }
                if (node.hasCluster(ep, MatterProtocol.CLUSTER_BOOLEAN_STATE)) {
                    // BooleanState TRUE means the contact is closed, so the sensor is on while the contact is open (as HA shows it).
                    val closed = node.flag(ep, MatterProtocol.CLUSTER_BOOLEAN_STATE, MatterProtocol.ATTR_STATE_VALUE)
                    val state = closed?.let { if (it) States.OFF else States.ON } ?: States.UNKNOWN
                    entity("contact$sfx", "binary_sensor", state, deviceClass = "door", suffix = suffix)
                    legacy = legacy ?: "SENSOR"
                }
                node.number(ep, MatterProtocol.CLUSTER_POWER_SOURCE, MatterProtocol.ATTR_BATTERY_HALF_PERCENT)?.let {
                    entity("battery$sfx", "sensor", formatReading(it / 2), unit = "%", deviceClass = "battery", suffix = suffix?.let { s -> "$s battery" } ?: "battery")
                }
            }
            if (entities.isEmpty()) continue
            val label = (node.attributes["0/${MatterProtocol.CLUSTER_BASIC}/${MatterProtocol.ATTR_NODE_LABEL}"] as? JsonPrimitive)?.content?.ifBlank { null }
            val product = (node.attributes["0/${MatterProtocol.CLUSTER_BASIC}/${MatterProtocol.ATTR_PRODUCT_NAME}"] as? JsonPrimitive)?.content?.ifBlank { null }
            val vendor = (node.attributes["0/${MatterProtocol.CLUSTER_BASIC}/${MatterProtocol.ATTR_VENDOR_NAME}"] as? JsonPrimitive)?.content?.ifBlank { null }
            val version = (node.attributes["0/${MatterProtocol.CLUSTER_BASIC}/${MatterProtocol.ATTR_SOFTWARE_VERSION}"] as? JsonPrimitive)?.content?.ifBlank { null }
            specs += DeviceSpec(
                localId = localId, name = label ?: product ?: "Matter node ${node.nodeId}", entities = entities,
                manufacturer = vendor, model = product, swVersion = version, legacyType = legacy,
            )
        }
        return Built(specs, actions)
    }

}
