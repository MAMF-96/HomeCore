package com.homecore.smarthome.automation

import com.homecore.smarthome.entity.LegacyKeys
import com.homecore.smarthome.entity.States
import com.homecore.smarthome.entity.slugify
import com.homecore.smarthome.entity.LegacyIntegrationBridge
import com.homecore.smarthome.model.AutomationAction
import com.homecore.smarthome.model.AutomationCondition
import com.homecore.smarthome.model.AutomationRule
import com.homecore.smarthome.model.AutomationTrigger
import com.homecore.smarthome.model.DeviceCommand
import com.homecore.smarthome.model.Metric
import com.homecore.smarthome.model.SmartDevice
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * Converts the app's legacy [AutomationRule]s (device-id based) into Home Assistant automation
 * configs for [AutomationManager], so the Local Hub runs one engine in entity mode.
 *
 * Devices are resolved to entities through the entity registry ([entityOf]); a device that was
 * never seen yields a placeholder `sensor.unresolved_<id>` that simply never matches, and the
 * conversion is re-run whenever the registry changes. Device commands become the equivalent
 * service call on the main entity, or `homecore.device_command` when the device is unknown.
 */
class LegacyAutomationMigration(
    /** Entity id of a legacy device's sub-entity ([LegacyKeys]), or null when it's not registered. */
    private val entityOf: (deviceId: String, key: String) -> String?,
    /** The current legacy device (for service-call translation), or null. */
    private val deviceOf: (deviceId: String) -> SmartDevice? = { null },
    /** Entity id of a legacy scene, or null. */
    private val sceneEntityOf: (sceneId: String) -> String? = { null },
) {

    fun convert(rule: AutomationRule): JsonObject = buildJsonObject {
        put("id", idOf(rule.id))
        put("alias", rule.name)
        put("description", "Migrated from app automation ${rule.id}")
        put("mode", "single")
        put("max_exceeded", "silent")
        put("triggers", JsonArray(rule.triggers.map(::trigger)))
        if (rule.conditions.isNotEmpty()) put("conditions", JsonArray(rule.conditions.map(::condition)))
        put("actions", JsonArray(rule.actions.map(::action)))
    }

    private fun main(deviceId: String) = entityOf(deviceId, LegacyKeys.MAIN) ?: unresolved(deviceId)

    /** `to`/`from` filters for "device switched on/off" on its main entity (by domain). */
    private fun onOffStates(entityId: String, on: Boolean): Pair<List<String>, Boolean> = when (entityId.substringBefore('.')) {
        // climate: any hvac mode counts as on.
        "climate" -> if (on) listOf(States.OFF, States.UNAVAILABLE, States.UNKNOWN) to true else listOf(States.OFF) to false
        "camera" -> listOf(if (on) States.STREAMING else States.IDLE) to false
        else -> listOf(if (on) States.ON else States.OFF) to false
    }

    private fun trigger(t: AutomationTrigger): JsonObject = when (t) {
        is AutomationTrigger.Time -> buildJsonObject { put("trigger", "time"); put("at", hhmmss(t.at, 0)) }
        is AutomationTrigger.State -> buildJsonObject {
            val e = main(t.deviceId)
            put("trigger", "state"); put("entity_id", e)
            val (states, negate) = onOffStates(e, t.on)
            if (negate) { put("from", States.OFF); put("not_to", strings(states)) }
            else { put("to", single(states)); put("not_from", strings(listOf(States.UNAVAILABLE, States.UNKNOWN))) }
        }
        is AutomationTrigger.NumericState -> buildJsonObject {
            put("trigger", "numeric_state")
            numeric(t.deviceId, t.metric)
            t.above?.let { put("above", it) }
            t.below?.let { put("below", it) }
        }
    }

    private fun condition(c: AutomationCondition): JsonObject = when (c) {
        is AutomationCondition.State -> {
            val e = main(c.deviceId)
            val (states, negate) = onOffStates(e, c.on)
            if (negate) buildJsonObject {
                put("condition", "not")
                put("conditions", buildJsonArray { add(buildJsonObject { put("condition", "state"); put("entity_id", e); put("state", strings(states)) }) })
            } else buildJsonObject { put("condition", "state"); put("entity_id", e); put("state", single(states)) }
        }
        is AutomationCondition.NumericState -> buildJsonObject {
            put("condition", "numeric_state")
            numeric(c.deviceId, c.metric)
            c.above?.let { put("above", it) }
            c.below?.let { put("below", it) }
        }
        // Legacy windows include the `before` minute; HA's `before` is exclusive.
        is AutomationCondition.TimeWindow -> buildJsonObject {
            put("condition", "time"); put("after", hhmmss(c.after, 0)); put("before", hhmmss(c.before, 59))
        }
    }

    private fun kotlinx.serialization.json.JsonObjectBuilder.numeric(deviceId: String, metric: Metric) {
        when (metric) {
            Metric.TEMPERATURE -> {
                val sensor = entityOf(deviceId, LegacyKeys.TEMPERATURE)
                if (sensor != null) put("entity_id", sensor) else { put("entity_id", main(deviceId)); put("attribute", "current_temperature") }
            }
            Metric.HUMIDITY -> put("entity_id", entityOf(deviceId, LegacyKeys.HUMIDITY) ?: unresolved(deviceId))
            Metric.POWER -> put("entity_id", entityOf(deviceId, LegacyKeys.POWER) ?: unresolved(deviceId))
            Metric.TARGET_TEMP -> { put("entity_id", main(deviceId)); put("attribute", "temperature") }
            // Legacy brightness is a percentage; the light entity carries 0-255.
            Metric.BRIGHTNESS -> {
                put("entity_id", main(deviceId))
                put("value_template", "{{ ((state.attributes.brightness | float(0)) * 100 / 255) | round(0) }}")
            }
        }
    }

    private fun action(a: AutomationAction): JsonObject = when (a) {
        is AutomationAction.Device -> deviceAction(a.command)
        is AutomationAction.Scene -> sceneEntityOf(a.sceneId)?.let { e ->
            buildJsonObject { put("action", "scene.turn_on"); putJsonObject("target") { put("entity_id", e) } }
        } ?: buildJsonObject { put("action", "homecore.run_scene"); putJsonObject("data") { put("scene_id", a.sceneId) } }
        is AutomationAction.Delay -> buildJsonObject { putJsonObject("delay") { put("seconds", a.seconds) } }
        is AutomationAction.Notify -> buildJsonObject { put("action", "notify.notify"); putJsonObject("data") { put("message", a.message) } }
    }

    private fun deviceAction(cmd: DeviceCommand): JsonObject {
        val device = deviceOf(cmd.deviceId)
        val entity = entityOf(cmd.deviceId, LegacyKeys.MAIN)
        val call = device?.let { LegacyIntegrationBridge.serviceCallFor(it, cmd) }
        if (call != null && entity != null) {
            val (domain, service, data) = call
            return buildJsonObject {
                put("action", "$domain.$service")
                putJsonObject("target") { put("entity_id", entity) }
                if (data.isNotEmpty()) put("data", data)
            }
        }
        return buildJsonObject {
            put("action", DEVICE_COMMAND_SERVICE)
            put("data", json.encodeToJsonElement(DeviceCommand.serializer(), cmd))
        }
    }

    companion object {
        const val SOURCE = "legacy"
        const val PREFIX = "legacy_"
        /** Service (`homecore.device_command`) that sends a raw legacy [DeviceCommand]; data is the command JSON. */
        const val DEVICE_COMMAND_SERVICE = "homecore.device_command"
        private val json = Json { encodeDefaults = false; explicitNulls = false }

        fun idOf(ruleId: String) = PREFIX + ruleId
        fun ruleIdOf(automationId: String): String? = automationId.takeIf { it.startsWith(PREFIX) }?.removePrefix(PREFIX)

        fun decodeCommand(data: JsonObject): DeviceCommand = json.decodeFromJsonElement(DeviceCommand.serializer(), data)

        private fun unresolved(deviceId: String) = "sensor.unresolved_" + slugify(deviceId).ifEmpty { "device" }

        /** "7:5" / "07:05" / "07:05:30" → "07:05:SS". */
        internal fun hhmmss(t: String, seconds: Int): String {
            val parts = t.trim().split(':')
            val h = parts.getOrNull(0)?.toIntOrNull()?.coerceIn(0, 23) ?: 0
            val m = parts.getOrNull(1)?.toIntOrNull()?.coerceIn(0, 59) ?: 0
            val s = parts.getOrNull(2)?.toIntOrNull()?.coerceIn(0, 59) ?: seconds
            return "${h.toString().padStart(2, '0')}:${m.toString().padStart(2, '0')}:${s.toString().padStart(2, '0')}"
        }

        private fun strings(l: List<String>): JsonElement = JsonArray(l.map(::JsonPrimitive))
        private fun single(l: List<String>): JsonElement = if (l.size == 1) JsonPrimitive(l[0]) else strings(l)
    }
}
