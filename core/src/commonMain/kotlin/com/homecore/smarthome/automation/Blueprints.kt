package com.homecore.smarthome.automation

import com.homecore.smarthome.entity.slugify
import com.homecore.smarthome.yaml.Yaml
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** A stored blueprint: [path] (`homecore/motion_light.yaml`) and its full document ([raw], with the `blueprint:` header). */
data class Blueprint(val path: String, val raw: JsonObject, val builtIn: Boolean = false) {
    val header: JsonObject get() = raw["blueprint"] as JsonObject
    val domain: String get() = header.str("domain")!!
    val name: String get() = header.str("name") ?: path

    /** Inputs flattened (HA input sections `{section: {input: {...}}}` included). */
    val inputs: Map<String, JsonObject> get() = flattenInputs(header["input"] as? JsonObject ?: JsonObject(emptyMap()))

    companion object {
        private fun flattenInputs(o: JsonObject): Map<String, JsonObject> {
            val out = LinkedHashMap<String, JsonObject>()
            for ((k, v) in o) {
                val spec = v as? JsonObject ?: JsonObject(emptyMap())
                val nested = spec["input"] as? JsonObject
                if (nested != null) out += flattenInputs(nested) else out[k] = spec
            }
            return out
        }
    }
}

/**
 * Blueprints (`use_blueprint: {path, input}`): `!input name` markers in the body are replaced by the given inputs
 * (or their defaults). Stored in the [JsonDocStore]; a few built-ins are always present.
 */
class BlueprintManager(private val docs: JsonDocStore) {
    private val _blueprints = MutableStateFlow(BUILT_IN.associateBy { it.path } + docs.readList(KEY).mapNotNull(::fromStored).associateBy { it.path })
    val blueprints: StateFlow<Map<String, Blueprint>> = _blueprints.asStateFlow()

    fun list(domain: String? = null): List<Blueprint> = _blueprints.value.values.filter { domain == null || it.domain == domain }

    fun get(path: String): Blueprint? = _blueprints.value[path]

    /** Validates and stores a blueprint from YAML or JSON text; [path] defaults to `imported/<slug of name>.yaml`. */
    fun import(text: String, path: String? = null, overwrite: Boolean = false): Blueprint {
        val doc = try { Yaml.parseAny(text) } catch (e: Exception) { throw ConfigException("Not valid YAML/JSON: ${e.message}") }
        return save(doc as? JsonObject ?: throw ConfigException("A blueprint must be a mapping"), path, overwrite)
    }

    fun save(raw: JsonObject, path: String? = null, overwrite: Boolean = false): Blueprint {
        val header = raw["blueprint"] as? JsonObject ?: throw ConfigException("Missing 'blueprint:' section")
        val domain = header.str("domain")
        if (domain != "automation" && domain != "script") throw ConfigException("Blueprint domain must be automation or script")
        val name = header.str("name") ?: throw ConfigException("Blueprint needs a name")
        val p = (path ?: "imported/${slugify(name).ifEmpty { "blueprint" }}.yaml").trim()
        if (!Regex("^[a-zA-Z0-9_./-]{1,200}$").matches(p) || ".." in p) throw ConfigException("Invalid blueprint path '$p'")
        val existing = _blueprints.value[p]
        if (existing?.builtIn == true) throw ConfigException("'$p' is a built-in blueprint")
        if (existing != null && !overwrite) throw ConfigException("Blueprint '$p' already exists")
        val bp = Blueprint(p, raw)
        // Validate the body with placeholder inputs, so errors surface on import.
        substitute(bp, bp.inputs.keys.associateWith { JsonPrimitive("input.placeholder") }, validateOnly = true)
        _blueprints.update { it + (p to bp) }
        persist()
        return bp
    }

    fun delete(path: String, inUse: Boolean) {
        val bp = _blueprints.value[path] ?: throw ConfigException("Blueprint '$path' not found")
        if (bp.builtIn) throw ConfigException("Built-in blueprints cannot be deleted")
        if (inUse) throw ConfigException("Blueprint '$path' is in use")
        _blueprints.update { it - path }
        persist()
    }

    /**
     * Resolves a config that uses a blueprint: returns the body with inputs substituted, merged with the config's
     * own keys (`id`, `alias`, `description`, `mode`…). Configs without `use_blueprint` are returned as is.
     */
    fun resolve(config: JsonObject): JsonObject {
        val use = config["use_blueprint"] as? JsonObject ?: return config
        val path = use.str("path") ?: throw ConfigException("use_blueprint needs a path")
        val bp = get(path) ?: throw ConfigException("Blueprint '$path' not found")
        val inputs = use["input"] as? JsonObject ?: JsonObject(emptyMap())
        val body = substitute(bp, inputs, validateOnly = false)
        return JsonObject(body + config.filterKeys { it != "use_blueprint" })
    }

    private fun substitute(bp: Blueprint, given: Map<String, JsonElement>, validateOnly: Boolean): JsonObject {
        val values = LinkedHashMap<String, JsonElement>()
        for ((name, spec) in bp.inputs) {
            values[name] = if (validateOnly) spec["default"] ?: given.getValue(name)
            else given[name] ?: spec["default"] ?: throw ConfigException("Missing input '$name'")
        }
        given.keys.filter { it !in bp.inputs }.takeIf { it.isNotEmpty() && !validateOnly }?.let { throw ConfigException("Unknown input(s) ${it.joinToString()}") }
        val body = JsonObject(bp.raw.filterKeys { it != "blueprint" })
        val out = replace(body, values) as JsonObject
        if (validateOnly) {
            if (bp.domain == "automation") ConfigParser.automation(JsonObject(out + ("id" to JsonPrimitive("blueprint_check"))))
            else ConfigParser.script("blueprint_check", out)
        }
        return out
    }

    private fun replace(e: JsonElement, values: Map<String, JsonElement>): JsonElement = when (e) {
        is JsonObject -> {
            val input = e.takeIf { it.size == 1 }?.get(Yaml.INPUT_TAG) as? JsonPrimitive
            if (input != null) values[input.content] ?: throw ConfigException("Unknown input '${input.content}'")
            else JsonObject(e.mapValues { replace(it.value, values) })
        }
        is JsonArray -> JsonArray(e.map { replace(it, values) })
        else -> e
    }

    private fun persist() = docs.writeList(KEY, _blueprints.value.values.filter { !it.builtIn }.map { bp ->
        buildJsonObject { put("path", bp.path); put("blueprint", bp.raw) }
    })

    private fun fromStored(o: JsonObject): Blueprint? {
        val path = o.str("path") ?: return null
        val raw = o["blueprint"] as? JsonObject ?: return null
        return Blueprint(path, raw)
    }

    /** `blueprint/list` entry. */
    fun summary(bp: Blueprint): JsonObject = buildJsonObject {
        put("path", bp.path)
        put("metadata", bp.header)
        put("built_in", bp.builtIn)
    }

    companion object {
        const val KEY = "core.blueprints"

        private fun builtIn(path: String, yaml: String) = Blueprint(path, Yaml.parse(yaml) as JsonObject, builtIn = true)

        val BUILT_IN: List<Blueprint> = listOf(
            builtIn("homecore/motion_light.yaml", """
                blueprint:
                  name: Motion-activated light
                  description: Turn a light on when motion is detected and off after no motion for a while.
                  domain: automation
                  input:
                    motion_entity:
                      name: Motion sensor
                      selector: {entity: {domain: binary_sensor}}
                    light_target:
                      name: Light
                      selector: {target: {entity: {domain: light}}}
                    no_motion_wait:
                      name: Wait time
                      description: Seconds to wait after the last motion
                      default: 120
                      selector: {number: {min: 0, max: 3600, unit_of_measurement: seconds}}
                mode: restart
                max_exceeded: silent
                triggers:
                  - trigger: state
                    entity_id: !input motion_entity
                    from: "off"
                    to: "on"
                actions:
                  - action: light.turn_on
                    target: !input light_target
                  - wait_for_trigger:
                      - trigger: state
                        entity_id: !input motion_entity
                        from: "on"
                        to: "off"
                  - delay: !input no_motion_wait
                  - action: light.turn_off
                    target: !input light_target
            """.trimIndent()),
            builtIn("homecore/turn_off_after.yaml", """
                blueprint:
                  name: Turn off after a while
                  description: Turn an entity off some minutes after it was turned on.
                  domain: automation
                  input:
                    target_entity:
                      name: Entity
                      selector: {entity: {}}
                    minutes:
                      name: Minutes
                      default: 10
                      selector: {number: {min: 1, max: 1440}}
                mode: single
                triggers:
                  - trigger: state
                    entity_id: !input target_entity
                    to: "on"
                    for:
                      minutes: !input minutes
                actions:
                  - action: homeassistant.turn_off
                    target:
                      entity_id: !input target_entity
            """.trimIndent()),
            builtIn("homecore/camera_motion_alarm.yaml", """
                blueprint:
                  name: Camera motion triggers the alarm
                  description: When a camera (or motion sensor) detects motion while the alarm panel is armed, trigger the alarm.
                  domain: automation
                  input:
                    motion_entity:
                      name: Camera motion sensor
                      selector: {entity: {domain: binary_sensor, device_class: motion}}
                    alarm_panel:
                      name: Alarm panel
                      selector: {entity: {domain: alarm_control_panel}}
                    armed_states:
                      name: Armed states that react
                      default: [armed_away, armed_night, armed_vacation]
                      selector: {select: {multiple: true, options: [armed_away, armed_home, armed_night, armed_vacation, armed_custom_bypass]}}
                mode: single
                max_exceeded: silent
                triggers:
                  - trigger: state
                    entity_id: !input motion_entity
                    to: "on"
                conditions:
                  - condition: state
                    entity_id: !input alarm_panel
                    state: !input armed_states
                actions:
                  - action: alarm_control_panel.alarm_trigger
                    target:
                      entity_id: !input alarm_panel
            """.trimIndent()),
            builtIn("homecore/notify_on_state.yaml", """
                blueprint:
                  name: Notify on state
                  description: Send a notification when an entity reaches a state.
                  domain: automation
                  input:
                    watched_entity:
                      name: Entity
                      selector: {entity: {}}
                    target_state:
                      name: State
                      default: "on"
                    message:
                      name: Message
                      default: "{{ trigger.to_state.name }} is {{ trigger.to_state.state }}"
                triggers:
                  - trigger: state
                    entity_id: !input watched_entity
                    to: !input target_state
                actions:
                  - action: notify.notify
                    data:
                      message: !input message
            """.trimIndent()),
        )
    }
}
