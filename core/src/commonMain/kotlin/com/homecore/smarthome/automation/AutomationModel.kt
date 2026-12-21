package com.homecore.smarthome.automation

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull

/** An automation / script / scene / helper config that does not validate. */
open class ConfigException(message: String) : Exception(message)

/** Run modes (HA `mode`). */
enum class RunMode(val wire: String) {
    SINGLE("single"), RESTART("restart"), QUEUED("queued"), PARALLEL("parallel");

    companion object {
        fun parse(s: String?): RunMode = if (s == null) SINGLE else entries.firstOrNull { it.wire == s } ?: throw ConfigException("Invalid mode '$s'")
    }
}

/** `to:` / `from:` of a state trigger: absent (any state change), explicit null (any change incl. attributes) or values. */
data class StateFilter(val values: Set<String>?, val explicitNull: Boolean = false) {
    val isAbsent get() = values == null && !explicitNull
    fun matches(state: String?): Boolean = values == null || (state != null && state in values)

    companion object {
        val ABSENT = StateFilter(null)
        fun of(o: JsonObject, key: String): StateFilter = when {
            key !in o -> ABSENT
            o[key] is JsonNull -> StateFilter(null, explicitNull = true)
            else -> StateFilter(strings(o[key]).toSet())
        }
    }
}

// ---------------------------------------------------------------------------------------------- triggers

sealed interface TriggerConfig {
    val raw: JsonObject
    val id: String?
    val alias: String? get() = raw.str("alias")
    val enabled: Boolean get() = raw.bool("enabled") ?: true
    val variables: JsonObject? get() = raw["variables"] as? JsonObject
    val platform: String

    data class State(
        override val raw: JsonObject, override val id: String?,
        val entityIds: List<String>, val from: StateFilter, val to: StateFilter,
        val notFrom: Set<String>, val notTo: Set<String>, val attribute: String?, val forDuration: JsonElement?,
    ) : TriggerConfig { override val platform = "state" }

    data class NumericState(
        override val raw: JsonObject, override val id: String?,
        val entityIds: List<String>, val attribute: String?, val valueTemplate: String?,
        val above: JsonElement?, val below: JsonElement?, val forDuration: JsonElement?,
    ) : TriggerConfig { override val platform = "numeric_state" }

    data class Time(override val raw: JsonObject, override val id: String?, val at: List<JsonElement>, val weekdays: List<String>?) : TriggerConfig {
        override val platform = "time"
    }

    data class TimePattern(override val raw: JsonObject, override val id: String?, val hours: String?, val minutes: String?, val seconds: String?) : TriggerConfig {
        override val platform = "time_pattern"
    }

    data class Sun(override val raw: JsonObject, override val id: String?, val event: String, val offset: JsonElement?) : TriggerConfig {
        override val platform = "sun"
    }

    data class Event(override val raw: JsonObject, override val id: String?, val eventTypes: List<String>, val eventData: JsonObject?) : TriggerConfig {
        override val platform = "event"
    }

    data class Lifecycle(override val raw: JsonObject, override val id: String?, val event: String) : TriggerConfig {
        override val platform = "homeassistant"
    }

    data class Template(override val raw: JsonObject, override val id: String?, val valueTemplate: String, val forDuration: JsonElement?) : TriggerConfig {
        override val platform = "template"
    }

    /** Fires at the start or end of events of calendar entities (HA `calendar` trigger), shifted by [offset]. */
    data class Calendar(override val raw: JsonObject, override val id: String?, val entityIds: List<String>, val event: String, val offset: JsonElement?) : TriggerConfig {
        override val platform = "calendar"
    }

    /** Fires when a tracker (device_tracker / person) enters or leaves a `zone.*` entity (HA `zone` trigger). */
    data class Zone(override val raw: JsonObject, override val id: String?, val entityIds: List<String>, val zone: String, val event: String) : TriggerConfig {
        override val platform = "zone"
    }

    data class Webhook(override val raw: JsonObject, override val id: String?, val webhookId: String, val allowedMethods: Set<String>, val localOnly: Boolean) : TriggerConfig {
        override val platform = "webhook"
    }
}

// ---------------------------------------------------------------------------------------------- conditions

sealed interface ConditionConfig {
    val raw: JsonElement
    val enabled: Boolean get() = (raw as? JsonObject)?.bool("enabled") ?: true

    data class State(override val raw: JsonObject, val entityIds: List<String>, val states: List<String>, val attribute: String?, val forDuration: JsonElement?, val matchAny: Boolean) : ConditionConfig
    data class NumericState(override val raw: JsonObject, val entityIds: List<String>, val attribute: String?, val valueTemplate: String?, val above: JsonElement?, val below: JsonElement?) : ConditionConfig
    data class Time(override val raw: JsonObject, val after: JsonElement?, val before: JsonElement?, val weekdays: List<String>?) : ConditionConfig
    data class Sun(override val raw: JsonObject, val after: String?, val afterOffset: JsonElement?, val before: String?, val beforeOffset: JsonElement?) : ConditionConfig
    data class Template(override val raw: JsonElement, val valueTemplate: String) : ConditionConfig
    data class And(override val raw: JsonElement, val conditions: List<ConditionConfig>) : ConditionConfig
    data class Or(override val raw: JsonElement, val conditions: List<ConditionConfig>) : ConditionConfig
    data class Not(override val raw: JsonElement, val conditions: List<ConditionConfig>) : ConditionConfig
    data class Trigger(override val raw: JsonObject, val ids: List<String>) : ConditionConfig
    /** True when every tracker is inside the `zone.*` entity [zone]. */
    data class Zone(override val raw: JsonObject, val entityIds: List<String>, val zone: String) : ConditionConfig
}

// ---------------------------------------------------------------------------------------------- actions

sealed interface ActionConfig {
    val raw: JsonObject
    val alias: String? get() = raw.str("alias")
    val enabled: Boolean get() = raw.bool("enabled") ?: true
    val continueOnError: Boolean get() = raw.bool("continue_on_error") ?: false

    /** `action: domain.service` (or legacy `service:`), possibly a template. */
    data class Service(override val raw: JsonObject, val service: String, val target: JsonElement?, val data: JsonObject, val responseVariable: String?) : ActionConfig
    data class Delay(override val raw: JsonObject, val duration: JsonElement) : ActionConfig
    data class WaitTemplate(override val raw: JsonObject, val template: String, val timeout: JsonElement?, val continueOnTimeout: Boolean) : ActionConfig
    data class WaitForTrigger(override val raw: JsonObject, val triggers: List<TriggerConfig>, val timeout: JsonElement?, val continueOnTimeout: Boolean) : ActionConfig
    data class Choose(override val raw: JsonObject, val options: List<Pair<List<ConditionConfig>, List<ActionConfig>>>, val default: List<ActionConfig>?) : ActionConfig
    data class If(override val raw: JsonObject, val conditions: List<ConditionConfig>, val then: List<ActionConfig>, val otherwise: List<ActionConfig>?) : ActionConfig
    data class Repeat(
        override val raw: JsonObject, val count: JsonElement?, val whileConditions: List<ConditionConfig>?,
        val untilConditions: List<ConditionConfig>?, val forEach: JsonElement?, val sequence: List<ActionConfig>,
    ) : ActionConfig
    data class Parallel(override val raw: JsonObject, val branches: List<List<ActionConfig>>) : ActionConfig
    data class Sequence(override val raw: JsonObject, val actions: List<ActionConfig>) : ActionConfig
    data class Variables(override val raw: JsonObject, val variables: JsonObject) : ActionConfig
    data class Stop(override val raw: JsonObject, val reason: String, val error: Boolean, val responseVariable: String?) : ActionConfig
    data class FireEvent(override val raw: JsonObject, val event: String, val eventData: JsonObject) : ActionConfig
    data class Scene(override val raw: JsonObject, val sceneEntityId: String) : ActionConfig
    data class Condition(override val raw: JsonObject, val condition: ConditionConfig) : ActionConfig
}

/** One automation (validated). [raw] is what is stored and returned to editors, untouched. */
data class AutomationConfig(
    val raw: JsonObject,
    val id: String,
    val alias: String,
    val description: String?,
    val mode: RunMode,
    val max: Int,
    val initialState: Boolean?,
    val triggers: List<TriggerConfig>,
    val conditions: List<ConditionConfig>,
    val actions: List<ActionConfig>,
    val variables: JsonObject?,
    val triggerVariables: JsonObject?,
)

/** One script (validated). */
data class ScriptConfig(
    val raw: JsonObject,
    val id: String,
    val alias: String,
    val description: String?,
    val icon: String?,
    val mode: RunMode,
    val max: Int,
    val fields: JsonObject,
    val sequence: List<ActionConfig>,
    val variables: JsonObject?,
)

// ---------------------------------------------------------------------------------------------- parsing

object ConfigParser {
    private val ENTITY_ID = Regex("^[a-z0-9_]+\\.[a-z0-9_]+$")
    private const val MAX_DEPTH = 40

    fun automation(raw: JsonObject, fallbackId: String? = null): AutomationConfig {
        val id = raw.str("id") ?: fallbackId ?: throw ConfigException("Automation needs an id")
        val alias = raw.str("alias") ?: id
        val mode = RunMode.parse(raw.str("mode"))
        return AutomationConfig(
            raw = raw, id = id, alias = alias, description = raw.str("description"),
            mode = mode, max = maxOf(raw),
            initialState = raw.bool("initial_state"),
            triggers = triggers(raw["triggers"] ?: raw["trigger"] ?: throw ConfigException("Automation '$alias' needs triggers")),
            conditions = conditions(raw["conditions"] ?: raw["condition"]),
            actions = actions(raw["actions"] ?: raw["action"] ?: throw ConfigException("Automation '$alias' needs actions")),
            variables = raw["variables"]?.let { it as? JsonObject ?: throw ConfigException("variables must be a mapping") },
            triggerVariables = raw["trigger_variables"]?.let { it as? JsonObject ?: throw ConfigException("trigger_variables must be a mapping") },
        )
    }

    fun script(id: String, raw: JsonObject): ScriptConfig {
        if (!Regex("^[a-z0-9_]+$").matches(id)) throw ConfigException("Invalid script id '$id' (use a-z, 0-9 and _)")
        return ScriptConfig(
            raw = raw, id = id, alias = raw.str("alias") ?: id, description = raw.str("description"), icon = raw.str("icon"),
            mode = RunMode.parse(raw.str("mode")), max = maxOf(raw),
            fields = raw["fields"] as? JsonObject ?: JsonObject(emptyMap()),
            sequence = actions(raw["sequence"] ?: throw ConfigException("Script '$id' needs a sequence")),
            variables = raw["variables"] as? JsonObject,
        )
    }

    private fun maxOf(raw: JsonObject): Int =
        raw["max"]?.let { (it as? JsonPrimitive)?.intOrNull?.takeIf { n -> n in 1..1000 } ?: throw ConfigException("max must be 1-1000") } ?: 10

    // ------------------------------------------------------------------ triggers

    fun triggers(e: JsonElement?): List<TriggerConfig> = list(e).map { trigger(it as? JsonObject ?: throw ConfigException("A trigger must be a mapping")) }

    fun trigger(o: JsonObject): TriggerConfig {
        val platform = o.str("trigger") ?: o.str("platform") ?: throw ConfigException("Trigger needs 'trigger' (or 'platform')")
        val id = o.str("id") ?: (o["id"] as? JsonPrimitive)?.content
        return when (platform) {
            "state" -> TriggerConfig.State(
                o, id, entityIds(o, required = true), StateFilter.of(o, "from"), StateFilter.of(o, "to"),
                strings(o["not_from"]).toSet(), strings(o["not_to"]).toSet(), o.str("attribute"), o["for"],
            ).also {
                if (!it.from.isAbsent && it.notFrom.isNotEmpty()) throw ConfigException("Use from or not_from, not both")
                if (!it.to.isAbsent && it.notTo.isNotEmpty()) throw ConfigException("Use to or not_to, not both")
            }
            "numeric_state" -> TriggerConfig.NumericState(o, id, entityIds(o, true), o.str("attribute"), o.str("value_template"), o["above"], o["below"], o["for"])
                .also { if (it.above == null && it.below == null) throw ConfigException("numeric_state needs above or below") }
            "time" -> TriggerConfig.Time(o, id, list(o["at"] ?: throw ConfigException("time trigger needs 'at'")), o["weekday"]?.let(::strings)?.also(::checkWeekdays))
                .also { t -> t.at.forEach(::checkTimeSpec) }
            "time_pattern" -> TriggerConfig.TimePattern(o, id, o.anyStr("hours"), o.anyStr("minutes"), o.anyStr("seconds")).also(::checkPattern)
            "sun" -> TriggerConfig.Sun(o, id, o.str("event")?.takeIf { it == "sunrise" || it == "sunset" } ?: throw ConfigException("sun trigger needs event sunrise|sunset"), o["offset"])
            "event" -> TriggerConfig.Event(o, id, strings(o["event_type"]).ifEmpty { throw ConfigException("event trigger needs event_type") }, o["event_data"] as? JsonObject)
            "homeassistant", "homecore" -> TriggerConfig.Lifecycle(o, id, o.str("event")?.takeIf { it == "start" || it == "shutdown" } ?: throw ConfigException("homeassistant trigger needs event start|shutdown"))
            "template" -> TriggerConfig.Template(o, id, o.str("value_template") ?: throw ConfigException("template trigger needs value_template"), o["for"])
            "webhook" -> TriggerConfig.Webhook(
                o, id, o.str("webhook_id")?.takeIf { it.isNotBlank() } ?: throw ConfigException("webhook trigger needs webhook_id"),
                strings(o["allowed_methods"]).map { it.uppercase() }.toSet().ifEmpty { setOf("POST", "PUT") },
                o.bool("local_only") ?: true,
            )
            "zone" -> TriggerConfig.Zone(
                o, id, entityIds(o, required = true),
                o.str("zone")?.takeIf { ENTITY_ID.matches(it) && it.startsWith("zone.") } ?: throw ConfigException("zone trigger needs zone: zone.<id>"),
                o.str("event")?.takeIf { it == "enter" || it == "leave" } ?: throw ConfigException("zone trigger needs event enter|leave"),
            )
            "calendar" -> TriggerConfig.Calendar(
                o, id, entityIds(o, required = true),
                o.str("event")?.takeIf { it == "start" || it == "end" } ?: if (o["event"] == null) "start" else throw ConfigException("calendar trigger needs event start|end"),
                o["offset"],
            )
            "device" -> deviceTrigger(o, id)
            else -> throw ConfigException("Unsupported trigger '$platform'")
        }
    }

    /** Device triggers of entity-backed devices: `turned_on` / `turned_off` / `changed_states` become state triggers. */
    private fun deviceTrigger(o: JsonObject, id: String?): TriggerConfig {
        val entity = o.str("entity_id") ?: throw ConfigException("device trigger needs entity_id")
        val type = o.str("type") ?: throw ConfigException("device trigger needs type")
        val to = when (type) {
            "turned_on" -> StateFilter(setOf("on"))
            "turned_off" -> StateFilter(setOf("off"))
            "changed_states" -> StateFilter.ABSENT
            "opened" -> StateFilter(setOf("open", "on"))
            "closed" -> StateFilter(setOf("closed", "off"))
            else -> throw ConfigException("Unsupported device trigger type '$type'")
        }
        return TriggerConfig.State(o, id, listOf(entity), StateFilter.ABSENT, to, emptySet(), emptySet(), null, o["for"])
    }

    private fun checkPattern(t: TriggerConfig.TimePattern) {
        if (t.hours == null && t.minutes == null && t.seconds == null) throw ConfigException("time_pattern needs hours, minutes or seconds")
        listOf(t.hours to 23, t.minutes to 59, t.seconds to 59).forEach { (v, max) ->
            if (v == null || v == "*") return@forEach
            val n = v.removePrefix("/").toIntOrNull() ?: throw ConfigException("Invalid time_pattern value '$v'")
            if (n < 0 || n > max || (v.startsWith("/") && n == 0)) throw ConfigException("time_pattern value '$v' out of range")
        }
    }

    private fun checkTimeSpec(e: JsonElement) {
        when {
            e is JsonPrimitive && e.isString && ENTITY_ID.matches(e.content) -> Unit
            e is JsonPrimitive && e.isString -> TimeSpec.parseTime(e.content) ?: throw ConfigException("Invalid time '${e.content}'")
            e is JsonObject && e.str("entity_id") != null -> Unit
            else -> throw ConfigException("Invalid time '$e'")
        }
    }

    private fun checkWeekdays(days: List<String>) {
        days.forEach { if (it !in TimeSpec.WEEKDAYS) throw ConfigException("Invalid weekday '$it'") }
    }

    // ------------------------------------------------------------------ conditions

    fun conditions(e: JsonElement?, depth: Int = 0): List<ConditionConfig> = when (e) {
        null, JsonNull -> emptyList()
        else -> list(e).map { condition(it, depth) }
    }

    fun condition(e: JsonElement, depth: Int = 0): ConditionConfig {
        if (depth > MAX_DEPTH) throw ConfigException("Conditions nested too deep")
        if (e is JsonPrimitive && e.isString) return ConditionConfig.Template(e, e.content)
        val o = e as? JsonObject ?: throw ConfigException("A condition must be a mapping or a template")
        // Shorthands: {and: [...]}, {or: [...]}, {not: [...]}.
        for (k in listOf("and", "or", "not")) if (o.str("condition") == null && k in o) return group(k, o, o[k], depth)
        val kind = o.str("condition") ?: throw ConfigException("Condition needs 'condition'")
        return when (kind) {
            "state" -> ConditionConfig.State(
                o, entityIds(o, true), strings(o["state"]).ifEmpty { if (o["state"] is JsonNull) listOf("None") else throw ConfigException("state condition needs state") },
                o.str("attribute"), o["for"], o.str("match") == "any",
            )
            "numeric_state" -> ConditionConfig.NumericState(o, entityIds(o, true), o.str("attribute"), o.str("value_template"), o["above"], o["below"])
                .also { if (it.above == null && it.below == null) throw ConfigException("numeric_state needs above or below") }
            "time" -> ConditionConfig.Time(o, o["after"], o["before"], o["weekday"]?.let(::strings)?.also(::checkWeekdays))
                .also { c -> listOfNotNull(c.after, c.before).forEach(::checkTimeSpec) }
            "sun" -> ConditionConfig.Sun(o, o.str("after")?.also(::checkSunEvent), o["after_offset"], o.str("before")?.also(::checkSunEvent), o["before_offset"])
                .also { if (it.after == null && it.before == null) throw ConfigException("sun condition needs after or before") }
            "template" -> ConditionConfig.Template(o, o.str("value_template") ?: throw ConfigException("template condition needs value_template"))
            "and", "or", "not" -> group(kind, o, o["conditions"], depth)
            "zone" -> ConditionConfig.Zone(
                o, entityIds(o, true),
                o.str("zone")?.takeIf { ENTITY_ID.matches(it) && it.startsWith("zone.") } ?: throw ConfigException("zone condition needs zone: zone.<id>"),
            )
            "trigger" -> ConditionConfig.Trigger(o, strings(o["id"]).ifEmpty { throw ConfigException("trigger condition needs id") })
            "device" -> {
                val entity = o.str("entity_id") ?: throw ConfigException("device condition needs entity_id")
                val state = when (o.str("type")) { "is_on" -> "on"; "is_off" -> "off"; "is_open" -> "open"; "is_closed" -> "closed"; else -> throw ConfigException("Unsupported device condition type") }
                ConditionConfig.State(o, listOf(entity), listOf(state), null, o["for"], false)
            }
            else -> throw ConfigException("Unsupported condition '$kind'")
        }
    }

    private fun checkSunEvent(s: String) { if (s != "sunrise" && s != "sunset") throw ConfigException("Sun event must be sunrise or sunset") }

    private fun group(kind: String, raw: JsonElement, items: JsonElement?, depth: Int): ConditionConfig {
        val list = conditions(items ?: throw ConfigException("$kind condition needs conditions"), depth + 1)
        return when (kind) { "and" -> ConditionConfig.And(raw, list); "or" -> ConditionConfig.Or(raw, list); else -> ConditionConfig.Not(raw, list) }
    }

    // ------------------------------------------------------------------ actions

    fun actions(e: JsonElement?, depth: Int = 0): List<ActionConfig> = when (e) {
        null, JsonNull -> emptyList()
        else -> list(e).map { action(it as? JsonObject ?: throw ConfigException("An action must be a mapping"), depth) }
    }

    fun action(o: JsonObject, depth: Int = 0): ActionConfig {
        if (depth > MAX_DEPTH) throw ConfigException("Actions nested too deep")
        val d = depth + 1
        return when {
            "action" in o || "service" in o -> {
                val service = o.str("action") ?: o.str("service") ?: throw ConfigException("action must be a string")
                if (!Template.isTemplateString(service) && !Regex("^[a-z0-9_]+\\.[a-z0-9_]+$").matches(service)) throw ConfigException("Invalid service '$service'")
                val data = (o["data"] as? JsonObject ?: JsonObject(emptyMap())) + (o["data_template"] as? JsonObject ?: JsonObject(emptyMap()))
                if (o["data"] != null && o["data"] !is JsonObject) throw ConfigException("data must be a mapping")
                ActionConfig.Service(o, service, o["target"] ?: o["entity_id"]?.let { JsonObject(mapOf("entity_id" to it)) }, JsonObject(data), o.str("response_variable"))
            }
            "delay" in o -> ActionConfig.Delay(o, o["delay"]!!)
            "wait_template" in o -> ActionConfig.WaitTemplate(o, o.str("wait_template") ?: throw ConfigException("wait_template must be a string"), o["timeout"], o.bool("continue_on_timeout") ?: true)
            "wait_for_trigger" in o -> ActionConfig.WaitForTrigger(o, triggers(o["wait_for_trigger"]), o["timeout"], o.bool("continue_on_timeout") ?: true)
            "choose" in o -> ActionConfig.Choose(
                o,
                list(o["choose"]).map { opt ->
                    val ob = opt as? JsonObject ?: throw ConfigException("choose option must be a mapping")
                    conditions(ob["conditions"], d) to actions(ob["sequence"] ?: throw ConfigException("choose option needs sequence"), d)
                },
                o["default"]?.let { actions(it, d) },
            )
            "if" in o -> ActionConfig.If(o, conditions(o["if"], d), actions(o["then"] ?: throw ConfigException("if needs then"), d), o["else"]?.let { actions(it, d) })
            "repeat" in o -> {
                val r = o["repeat"] as? JsonObject ?: throw ConfigException("repeat must be a mapping")
                val kinds = listOf("count", "while", "until", "for_each").filter { it in r }
                if (kinds.size != 1) throw ConfigException("repeat needs exactly one of count, while, until, for_each")
                ActionConfig.Repeat(
                    o, r["count"], r["while"]?.let { conditions(it, d) }, r["until"]?.let { conditions(it, d) }, r["for_each"],
                    actions(r["sequence"] ?: throw ConfigException("repeat needs sequence"), d),
                )
            }
            "parallel" in o -> ActionConfig.Parallel(o, list(o["parallel"]).map { b ->
                val bo = b as? JsonObject ?: throw ConfigException("parallel branch must be a mapping")
                if ("sequence" in bo && bo.keys.all { it == "sequence" || it == "alias" }) actions(bo["sequence"], d) else listOf(action(bo, d))
            })
            "sequence" in o -> ActionConfig.Sequence(o, actions(o["sequence"], d))
            "variables" in o -> ActionConfig.Variables(o, o["variables"] as? JsonObject ?: throw ConfigException("variables must be a mapping"))
            "stop" in o -> ActionConfig.Stop(o, o.str("stop") ?: "", o.bool("error") ?: false, o.str("response_variable"))
            "event" in o -> ActionConfig.FireEvent(o, o.str("event") ?: throw ConfigException("event must be a string"), o["event_data"] as? JsonObject ?: JsonObject(emptyMap()))
            "scene" in o -> ActionConfig.Scene(o, o.str("scene") ?: throw ConfigException("scene must be an entity id"))
            "condition" in o -> ActionConfig.Condition(o, condition(o, d))
            else -> throw ConfigException("Unsupported action with keys ${o.keys}")
        }
    }

    // ------------------------------------------------------------------ helpers

    private fun entityIds(o: JsonObject, required: Boolean): List<String> {
        val ids = strings(o["entity_id"])
        if (required && ids.isEmpty()) throw ConfigException("entity_id is required")
        ids.forEach { if (!ENTITY_ID.matches(it) && !Template.isTemplateString(it)) throw ConfigException("Invalid entity id '$it'") }
        return ids
    }

    private fun list(e: JsonElement?): List<JsonElement> = when (e) {
        null, JsonNull -> emptyList()
        is JsonArray -> e
        else -> listOf(e)
    }

    private object Template {
        fun isTemplateString(s: String) = com.homecore.smarthome.template.Template.isTemplate(s)
    }
}

/** Strings of a string / comma list / JSON list value (`entity_id: a, b` or `[a, b]`). */
internal fun strings(e: JsonElement?): List<String> = when (e) {
    null, JsonNull -> emptyList()
    is JsonArray -> e.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p !is JsonNull }?.content }
    is JsonPrimitive -> if (e.isString) e.content.split(',').map { it.trim() }.filter { it.isNotEmpty() } else listOf(e.content)
    else -> emptyList()
}

internal fun JsonObject.str(k: String): String? = (this[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
internal fun JsonObject.anyStr(k: String): String? = (this[k] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content
internal fun JsonObject.bool(k: String): Boolean? = (this[k] as? JsonPrimitive)?.booleanOrNull
