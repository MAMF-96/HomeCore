package com.homecore.smarthome.integration.hue

import com.homecore.smarthome.entity.LegacyKeys
import com.homecore.smarthome.entity.States
import com.homecore.smarthome.integration.arr
import com.homecore.smarthome.integration.bool
import com.homecore.smarthome.integration.entity.DeviceSpec
import com.homecore.smarthome.integration.entity.EntitySpec
import com.homecore.smarthome.integration.int
import com.homecore.smarthome.integration.num
import com.homecore.smarthome.integration.obj
import com.homecore.smarthome.integration.str
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlin.math.roundToInt

/** What a controllable Hue entity maps to on the bridge. */
class HueTarget(val type: String, val id: String, val effectsV2: Boolean, val mirekMin: Int, val mirekMax: Int)

class HueSync(
    val specs: List<DeviceSpec>,
    /** device localId → target of its `main` light entity. */
    val lights: Map<String, HueTarget>,
    /** scene entity `localId#key` → scene resource id. */
    val scenes: Map<String, String>,
)

/** Hue resources → HomeCore devices and entities (docs/INTEGRATIONS.md, "Hue"). */
object HueEntities {
    const val BUTTON_EVENT_TYPES = "initial_press,repeat,short_release,long_release,double_short_release,long_press"

    fun build(model: HueProtocol.Model, sceneActivated: Map<String, String> = emptyMap()): HueSync {
        val devices = model.ofType("device").associateBy { it.str("id")!! }
        val connectivity = model.ofType("zigbee_connectivity").associate { (it.obj("owner")?.str("rid") ?: "") to it.str("status") }
        fun reachable(deviceId: String) = connectivity[deviceId].let { it == null || it == "connected" }

        val specs = ArrayList<DeviceSpec>()
        val lights = LinkedHashMap<String, HueTarget>()
        val scenes = LinkedHashMap<String, String>()
        val lightOwners = HashSet<String>()

        // Bulbs and plugs.
        for (l in model.ofType("light")) {
            val id = l.str("id") ?: continue
            val ownerId = l.obj("owner")?.str("rid") ?: id
            lightOwners += ownerId
            val dev = devices[ownerId]
            val name = dev?.obj("metadata")?.str("name") ?: l.obj("metadata")?.str("name") ?: "Hue light"
            val view = HueProtocol.lightView(l)
            val localId = "light-$id"
            val online = reachable(ownerId)
            lights[localId] = HueTarget("light", id, l.obj("effects_v2") != null, view.mirekMin, view.mirekMax)
            val product = dev?.obj("product_data")
            specs += DeviceSpec(
                localId = localId, name = name,
                manufacturer = product?.str("manufacturer_name"), model = product?.str("product_name") ?: product?.str("model_id"),
                swVersion = product?.str("software_version"), legacyType = "LIGHT",
                entities = listOf(EntitySpec(LegacyKeys.MAIN, "light", if (!online) States.UNAVAILABLE else if (view.on) States.ON else States.OFF, lightAttributes(view, group = null))),
            )
        }

        // Rooms and zones: grouped lights and their scenes.
        val groups = model.ofType("room") + model.ofType("zone")
        val scenesByGroup = model.ofType("scene").groupBy { it.obj("group")?.str("rid") }
        for (g in groups) {
            val gid = g.str("id") ?: continue
            val grouped = g.arr("services")?.filterIsInstance<JsonObject>()?.firstOrNull { it.str("rtype") == "grouped_light" }?.str("rid")
                ?.let { model.get("grouped_light", it) } ?: continue
            val name = g.obj("metadata")?.str("name") ?: "Hue group"
            val view = HueProtocol.lightView(grouped)
            val localId = "group-$gid"
            // A group's colour range follows its members; assume the wide default.
            lights[localId] = HueTarget("grouped_light", grouped.str("id")!!, false, view.mirekMin, view.mirekMax)
            val entities = ArrayList<EntitySpec>()
            entities += EntitySpec(LegacyKeys.MAIN, "light", if (view.on) States.ON else States.OFF, lightAttributes(view, group = g.str("type")))
            for (s in scenesByGroup[gid].orEmpty()) {
                val sid = s.str("id") ?: continue
                val key = "scene-$sid"
                scenes["$localId#$key"] = sid
                val sName = s.obj("metadata")?.str("name") ?: "Scene"
                entities += EntitySpec(
                    key, "scene", sceneActivated[sid] ?: States.UNKNOWN,
                    buildJsonObject { put("hue_scene", true); put("group_name", name); put("scene_id", sid) },
                    nameSuffix = sName,
                )
            }
            specs += DeviceSpec(localId, name, entities, manufacturer = "Signify", model = if (g.str("type") == "zone") "Hue zone" else "Hue room", legacyType = "LIGHT")
        }

        // Sensors and buttons: everything owned by a device that is not a light.
        val byOwner = HashMap<String, MutableList<JsonObject>>()
        for (type in listOf("motion", "camera_motion", "temperature", "light_level", "device_power", "button", "relative_rotary", "contact", "tamper")) {
            for (r in model.ofType(type)) {
                val owner = r.obj("owner")?.str("rid") ?: continue
                if (owner in lightOwners) continue
                byOwner.getOrPut(owner) { mutableListOf() } += r
            }
        }
        for ((ownerId, resources) in byOwner) {
            val dev = devices[ownerId] ?: continue
            val name = dev.obj("metadata")?.str("name") ?: "Hue sensor"
            val online = reachable(ownerId)
            val entities = ArrayList<EntitySpec>()
            fun state(v: String) = if (online) v else States.UNAVAILABLE
            for (r in resources) when (r.str("type")) {
                "motion", "camera_motion" -> {
                    val m = r.obj("motion")
                    val moving = m?.obj("motion_report")?.bool("motion") ?: m?.bool("motion") ?: false
                    entities += EntitySpec("motion", "binary_sensor", state(if (r.bool("enabled") == false) States.UNAVAILABLE else if (moving) States.ON else States.OFF), nameSuffix = "Motion", deviceClass = "motion")
                }
                "temperature" -> {
                    val t = r.obj("temperature")
                    val v = t?.obj("temperature_report")?.num("temperature") ?: t?.num("temperature")
                    entities += EntitySpec(LegacyKeys.TEMPERATURE, "sensor", state(v?.let { fmt(it) } ?: States.UNKNOWN), sensorAttrs("temperature", "°C"), "Temperature", "temperature", "°C")
                }
                "light_level" -> {
                    val l = r.obj("light")
                    val v = l?.obj("light_level_report")?.int("light_level") ?: l?.int("light_level")
                    entities += EntitySpec("illuminance", "sensor", state(v?.let { fmt(HueProtocol.lux(it)) } ?: States.UNKNOWN), sensorAttrs("illuminance", "lx"), "Illuminance", "illuminance", "lx")
                }
                "device_power" -> {
                    val p = r.obj("power_state")
                    entities += EntitySpec(LegacyKeys.BATTERY, "sensor", state(p?.int("battery_level")?.toString() ?: States.UNKNOWN), sensorAttrs("battery", "%"), "Battery", "battery", "%")
                }
                "button" -> {
                    val control = r.obj("metadata")?.int("control_id")?.toString() ?: r.str("id")!!.take(8)
                    val last = r.obj("button")?.obj("button_report")?.str("event") ?: r.obj("button")?.str("last_event")
                    entities += EntitySpec(
                        "button-$control", "event", States.UNKNOWN,
                        buildJsonObject {
                            putJsonArray("event_types") { BUTTON_EVENT_TYPES.split(',').forEach { add(it) } }
                            last?.let { put("event_type", it) }
                            put("button", control)
                        },
                        nameSuffix = "Button $control",
                    )
                }
                "contact" -> entities += EntitySpec("contact", "binary_sensor", state(if (r.str("state") == "no_contact") States.ON else States.OFF), nameSuffix = "Contact", deviceClass = "opening")
                "tamper" -> Unit
            }
            if (entities.isEmpty()) continue
            val product = dev.obj("product_data")
            val sensorLike = entities.any { it.key == "motion" || it.key == LegacyKeys.TEMPERATURE }
            specs += DeviceSpec(
                "sensor-$ownerId", name, entities,
                manufacturer = product?.str("manufacturer_name"), model = product?.str("product_name") ?: product?.str("model_id"),
                swVersion = product?.str("software_version"), legacyType = if (sensorLike) "SENSOR" else null,
            )
        }
        return HueSync(specs, lights, scenes)
    }

    private fun fmt(v: Double): String { val r = (v * 100).roundToInt() / 100.0; return if (r == r.toLong().toDouble()) r.toLong().toString() else r.toString() }

    private fun sensorAttrs(deviceClass: String, unit: String) = buildJsonObject {
        put("device_class", deviceClass); put("unit_of_measurement", unit); put("state_class", "measurement")
    }

    /** HA light attributes of a Hue light or group. */
    fun lightAttributes(v: HueProtocol.LightView, group: String?): JsonObject = buildJsonObject {
        val modes = buildList {
            if (v.hasColor) add("xy")
            if (v.hasCt) add("color_temp")
            if (isEmpty() && v.hasDimming) add("brightness")
            if (isEmpty()) add("onoff")
        }
        putJsonArray("supported_color_modes") { modes.forEach { add(it) } }
        put("color_mode", if (v.on) v.colorMode else null as String?)
        v.brightness255?.let { put("brightness", it) }
        if (v.hasCt) {
            put("min_color_temp_kelvin", HueProtocol.mirekToKelvin(v.mirekMax))
            put("max_color_temp_kelvin", HueProtocol.mirekToKelvin(v.mirekMin))
            v.mirek?.let { put("color_temp_kelvin", HueProtocol.mirekToKelvin(it)); put("color_temp", it) }
        }
        v.xy?.let { (x, y) ->
            putJsonArray("xy_color") { add(x); add(y) }
            if (v.on) {
                val (r, g, b) = HueProtocol.xyToRgb(x, y, 1.0)
                putJsonArray("rgb_color") { add(r); add(g); add(b) }
            }
        }
        if (v.effects.isNotEmpty()) {
            putJsonArray("effect_list") { v.effects.forEach { add(it) } }
            put("effect", v.effect ?: "none")
        }
        if (group != null) { put("is_hue_group", true); put("hue_type", group) }
        put("supported_features", if (v.effects.isNotEmpty()) 4 else 0)
    }
}
