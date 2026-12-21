package com.homecore.smarthome.automation.editor

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Form control of one block option. */
enum class BlockFieldKind {
    ENTITY, ENTITIES, STRING, STRINGS, TEMPLATE, NUMBER, NUMBER_OR_ENTITY, BOOLEAN, SELECT,
    /** `HH:MM:SS`, seconds, or `{hours, minutes, seconds}`. */
    DURATION,
    /** `HH:MM[:SS]` or an input_datetime / sensor entity. */
    TIME,
    /** One or more [TIME]s. */
    TIMES,
    WEEKDAYS,
    /** `domain.service`. */
    SERVICE,
    /** `{entity_id, device_id, area_id}`. */
    TARGET,
    /** A mapping edited as YAML (`data`, `variables`, `event_data`). */
    OBJECT,
}

/** [key] may be dotted for options inside a nested object (`repeat.count`). */
data class BlockField(val key: String, val kind: BlockFieldKind, val required: Boolean = false, val options: List<String> = emptyList(), val domains: Set<String> = emptySet())

data class BlockType(val kind: BlockKind, val type: String, val fields: List<BlockField>, val template: JsonObject)

/**
 * Every trigger, condition and action type of the engine (docs/AUTOMATIONS.md) with its form fields and the config a
 * new block starts from. The visual editor is generated from this; anything not listed stays editable as YAML.
 */
object BlockCatalog {
    private fun f(key: String, kind: BlockFieldKind, required: Boolean = false, options: List<String> = emptyList(), domains: Set<String> = emptySet()) =
        BlockField(key, kind, required, options, domains)

    private fun o(vararg p: Pair<String, Any?>): JsonObject = JsonObject(p.associate { (k, v) -> k to json(v) })

    private fun json(v: Any?): JsonElement = when (v) {
        null -> JsonNull
        is JsonElement -> v
        is String -> JsonPrimitive(v)
        is Number -> JsonPrimitive(v)
        is Boolean -> JsonPrimitive(v)
        is List<*> -> JsonArray(v.map(::json))
        is Map<*, *> -> JsonObject(v.entries.associate { (k, x) -> k.toString() to json(x) })
        else -> JsonPrimitive(v.toString())
    }

    private val triggerCommon = listOf(f("id", BlockFieldKind.STRING), f("alias", BlockFieldKind.STRING))
    private val conditionCommon = listOf(f("alias", BlockFieldKind.STRING))
    private val actionCommon = listOf(f("alias", BlockFieldKind.STRING), f("continue_on_error", BlockFieldKind.BOOLEAN))
    val SUN_EVENTS = listOf("sunrise", "sunset")

    val triggers: List<BlockType> = listOf(
        BlockType(BlockKind.TRIGGER, "state", listOf(
            f("entity_id", BlockFieldKind.ENTITIES, true), f("attribute", BlockFieldKind.STRING), f("from", BlockFieldKind.STRING),
            f("to", BlockFieldKind.STRING), f("for", BlockFieldKind.DURATION),
        ) + triggerCommon, o("trigger" to "state", "entity_id" to emptyList<String>())),
        BlockType(BlockKind.TRIGGER, "numeric_state", listOf(
            f("entity_id", BlockFieldKind.ENTITIES, true), f("attribute", BlockFieldKind.STRING), f("above", BlockFieldKind.NUMBER_OR_ENTITY),
            f("below", BlockFieldKind.NUMBER_OR_ENTITY), f("value_template", BlockFieldKind.TEMPLATE), f("for", BlockFieldKind.DURATION),
        ) + triggerCommon, o("trigger" to "numeric_state", "entity_id" to emptyList<String>(), "above" to 0)),
        BlockType(BlockKind.TRIGGER, "time", listOf(f("at", BlockFieldKind.TIMES, true), f("weekday", BlockFieldKind.WEEKDAYS)) + triggerCommon,
            o("trigger" to "time", "at" to "07:00:00")),
        BlockType(BlockKind.TRIGGER, "time_pattern", listOf(
            f("hours", BlockFieldKind.STRING), f("minutes", BlockFieldKind.STRING), f("seconds", BlockFieldKind.STRING),
        ) + triggerCommon, o("trigger" to "time_pattern", "minutes" to "/5")),
        BlockType(BlockKind.TRIGGER, "sun", listOf(f("event", BlockFieldKind.SELECT, true, SUN_EVENTS), f("offset", BlockFieldKind.DURATION)) + triggerCommon,
            o("trigger" to "sun", "event" to "sunset")),
        BlockType(BlockKind.TRIGGER, "event", listOf(f("event_type", BlockFieldKind.STRING, true), f("event_data", BlockFieldKind.OBJECT)) + triggerCommon,
            o("trigger" to "event", "event_type" to "my_event")),
        BlockType(BlockKind.TRIGGER, "homeassistant", listOf(f("event", BlockFieldKind.SELECT, true, listOf("start", "shutdown"))) + triggerCommon,
            o("trigger" to "homeassistant", "event" to "start")),
        BlockType(BlockKind.TRIGGER, "template", listOf(f("value_template", BlockFieldKind.TEMPLATE, true), f("for", BlockFieldKind.DURATION)) + triggerCommon,
            o("trigger" to "template", "value_template" to "{{ is_state('sun.sun', 'below_horizon') }}")),
        BlockType(BlockKind.TRIGGER, "calendar", listOf(
            f("entity_id", BlockFieldKind.ENTITY, true, domains = setOf("calendar")), f("event", BlockFieldKind.SELECT, options = listOf("start", "end")),
            f("offset", BlockFieldKind.DURATION),
        ) + triggerCommon, o("trigger" to "calendar", "entity_id" to "", "event" to "start")),
        BlockType(BlockKind.TRIGGER, "webhook", listOf(
            f("webhook_id", BlockFieldKind.STRING, true), f("allowed_methods", BlockFieldKind.STRINGS), f("local_only", BlockFieldKind.BOOLEAN),
        ) + triggerCommon, o("trigger" to "webhook", "webhook_id" to "my-webhook", "local_only" to true)),
        BlockType(BlockKind.TRIGGER, "device", listOf(
            f("entity_id", BlockFieldKind.ENTITY, true), f("type", BlockFieldKind.SELECT, true, listOf("turned_on", "turned_off", "changed_states", "opened", "closed")),
            f("for", BlockFieldKind.DURATION),
        ) + triggerCommon, o("trigger" to "device", "entity_id" to "", "type" to "turned_on")),
    )

    private val conditionTypes: List<BlockType> = listOf(
        BlockType(BlockKind.CONDITION, "state", listOf(
            f("entity_id", BlockFieldKind.ENTITIES, true), f("state", BlockFieldKind.STRINGS, true), f("attribute", BlockFieldKind.STRING),
            f("for", BlockFieldKind.DURATION), f("match", BlockFieldKind.SELECT, options = listOf("all", "any")),
        ) + conditionCommon, o("condition" to "state", "entity_id" to emptyList<String>(), "state" to "on")),
        BlockType(BlockKind.CONDITION, "numeric_state", listOf(
            f("entity_id", BlockFieldKind.ENTITIES, true), f("attribute", BlockFieldKind.STRING), f("above", BlockFieldKind.NUMBER_OR_ENTITY),
            f("below", BlockFieldKind.NUMBER_OR_ENTITY), f("value_template", BlockFieldKind.TEMPLATE),
        ) + conditionCommon, o("condition" to "numeric_state", "entity_id" to emptyList<String>(), "above" to 0)),
        BlockType(BlockKind.CONDITION, "time", listOf(f("after", BlockFieldKind.TIME), f("before", BlockFieldKind.TIME), f("weekday", BlockFieldKind.WEEKDAYS)) + conditionCommon,
            o("condition" to "time", "after" to "08:00:00", "before" to "22:00:00")),
        BlockType(BlockKind.CONDITION, "sun", listOf(
            f("after", BlockFieldKind.SELECT, options = SUN_EVENTS), f("after_offset", BlockFieldKind.DURATION),
            f("before", BlockFieldKind.SELECT, options = SUN_EVENTS), f("before_offset", BlockFieldKind.DURATION),
        ) + conditionCommon, o("condition" to "sun", "after" to "sunset")),
        BlockType(BlockKind.CONDITION, "template", listOf(f("value_template", BlockFieldKind.TEMPLATE, true)) + conditionCommon,
            o("condition" to "template", "value_template" to "{{ true }}")),
        BlockType(BlockKind.CONDITION, "and", conditionCommon, o("condition" to "and", "conditions" to emptyList<Any>())),
        BlockType(BlockKind.CONDITION, "or", conditionCommon, o("condition" to "or", "conditions" to emptyList<Any>())),
        BlockType(BlockKind.CONDITION, "not", conditionCommon, o("condition" to "not", "conditions" to emptyList<Any>())),
        BlockType(BlockKind.CONDITION, "trigger", listOf(f("id", BlockFieldKind.STRINGS, true)) + conditionCommon, o("condition" to "trigger", "id" to "")),
        BlockType(BlockKind.CONDITION, "device", listOf(
            f("entity_id", BlockFieldKind.ENTITY, true), f("type", BlockFieldKind.SELECT, true, listOf("is_on", "is_off", "is_open", "is_closed")),
        ) + conditionCommon, o("condition" to "device", "entity_id" to "", "type" to "is_on")),
    )
    val conditions: List<BlockType> get() = conditionTypes

    val actions: List<BlockType> = listOf(
        BlockType(BlockKind.ACTION, "service", listOf(
            f("action", BlockFieldKind.SERVICE, true), f("target", BlockFieldKind.TARGET), f("data", BlockFieldKind.OBJECT),
            f("response_variable", BlockFieldKind.STRING),
        ) + actionCommon, o("action" to "light.turn_on", "target" to mapOf("entity_id" to emptyList<String>()))),
        BlockType(BlockKind.ACTION, "delay", listOf(f("delay", BlockFieldKind.DURATION, true)) + actionCommon, o("delay" to "00:00:05")),
        BlockType(BlockKind.ACTION, "wait_template", listOf(
            f("wait_template", BlockFieldKind.TEMPLATE, true), f("timeout", BlockFieldKind.DURATION), f("continue_on_timeout", BlockFieldKind.BOOLEAN),
        ) + actionCommon, o("wait_template" to "{{ true }}")),
        BlockType(BlockKind.ACTION, "wait_for_trigger", listOf(f("timeout", BlockFieldKind.DURATION), f("continue_on_timeout", BlockFieldKind.BOOLEAN)) + actionCommon,
            o("wait_for_trigger" to emptyList<Any>())),
        BlockType(BlockKind.ACTION, "choose", actionCommon, o("choose" to listOf(mapOf("conditions" to emptyList<Any>(), "sequence" to emptyList<Any>())))),
        BlockType(BlockKind.ACTION, "if", actionCommon, o("if" to emptyList<Any>(), "then" to emptyList<Any>())),
        BlockType(BlockKind.ACTION, "repeat", listOf(f("repeat.count", BlockFieldKind.NUMBER), f("repeat.for_each", BlockFieldKind.OBJECT)) + actionCommon,
            o("repeat" to mapOf("count" to 2, "sequence" to emptyList<Any>()))),
        BlockType(BlockKind.ACTION, "parallel", actionCommon, o("parallel" to emptyList<Any>())),
        BlockType(BlockKind.ACTION, "sequence", actionCommon, o("sequence" to emptyList<Any>())),
        BlockType(BlockKind.ACTION, "variables", listOf(f("variables", BlockFieldKind.OBJECT, true)) + actionCommon, o("variables" to mapOf("x" to 1))),
        BlockType(BlockKind.ACTION, "stop", listOf(f("stop", BlockFieldKind.STRING, true), f("error", BlockFieldKind.BOOLEAN), f("response_variable", BlockFieldKind.STRING)) + actionCommon,
            o("stop" to "Done")),
        BlockType(BlockKind.ACTION, "event", listOf(f("event", BlockFieldKind.STRING, true), f("event_data", BlockFieldKind.OBJECT)) + actionCommon,
            o("event" to "my_event", "event_data" to emptyMap<String, Any>())),
        BlockType(BlockKind.ACTION, "scene", listOf(f("scene", BlockFieldKind.ENTITY, true, domains = setOf("scene"))) + actionCommon, o("scene" to "")),
        BlockType(BlockKind.ACTION, "condition", listOf(f("condition", BlockFieldKind.SELECT, true, conditionTypes.map { it.type })) + actionCommon,
            o("condition" to "state", "entity_id" to emptyList<String>(), "state" to "on")),
    )

    fun types(kind: BlockKind): List<BlockType> = when (kind) {
        BlockKind.TRIGGER -> triggers
        BlockKind.CONDITION -> conditions
        BlockKind.ACTION -> actions
        else -> emptyList()
    }

    fun type(kind: BlockKind, type: String): BlockType? = types(kind).firstOrNull { it.type == type }

    /** Form fields of [block]; a condition used as an action also shows its condition's fields. */
    fun fieldsOf(block: Block): List<BlockField> {
        if (block.kind == BlockKind.ACTION && block.type == "condition") {
            val sub = (block.fields["condition"] as? JsonPrimitive)?.content
            val subFields = conditionTypes.firstOrNull { it.type == sub }?.fields.orEmpty().filter { it.key != "alias" }
            return listOf(f("condition", BlockFieldKind.SELECT, true, conditionTypes.map { it.type })) + subFields + actionCommon
        }
        return type(block.kind, block.type)?.fields.orEmpty()
    }

    /** A fresh block of [type]. */
    fun newBlock(parser: BlockParser, kind: BlockKind, type: String): Block {
        if (kind == BlockKind.OPTION) return parser.option(o("conditions" to emptyList<Any>(), "sequence" to emptyList<Any>()))
        val t = type(kind, type) ?: throw IllegalArgumentException("Unknown $kind type '$type'")
        return parser.block(t.template, kind)
    }

    /** Switches a repeat block between `count`, `while`, `until` and `for_each`, keeping its sequence. */
    fun setRepeatMode(parser: BlockParser, block: Block, mode: String): Block {
        require(block.type == "repeat" && mode in REPEAT_MODES)
        val json = block.toJson() as JsonObject
        val r = (json["repeat"] as? JsonObject).orEmptyMap()
        val next = LinkedHashMap<String, JsonElement>()
        next[mode] = when (mode) {
            "count" -> r["count"] ?: JsonPrimitive(2)
            "for_each" -> r["for_each"] ?: JsonArray(listOf(JsonPrimitive("a"), JsonPrimitive("b")))
            else -> r[mode] ?: JsonArray(emptyList())
        }
        next["sequence"] = r["sequence"] ?: JsonArray(emptyList())
        return parser.action(JsonObject(json + ("repeat" to JsonObject(next)))).copy(id = block.id)
    }

    val REPEAT_MODES = listOf("count", "while", "until", "for_each")

    fun repeatMode(block: Block): String? = (block.fields["repeat"] as? JsonObject)?.keys?.firstOrNull { it in REPEAT_MODES }

    private fun JsonObject?.orEmptyMap() = this ?: JsonObject(emptyMap())
}

/** Language-neutral details of a block ("light.hall → on", "light.turn_on · light.kitchen", "00:00:05"). */
object BlockSummaries {
    fun of(b: Block): String {
        val f = b.fields
        fun s(k: String) = f[k]?.let(::text)
        return when (b.kind) {
            BlockKind.TRIGGER -> when (b.type) {
                "state" -> listOfNotNull(s("entity_id"), s("from")?.let { "from $it" }, s("to")?.let { "→ $it" }, s("for")?.let { "for $it" }).joinToString(" ")
                "numeric_state" -> listOfNotNull(s("entity_id"), s("above")?.let { "> $it" }, s("below")?.let { "< $it" }).joinToString(" ")
                "time" -> s("at").orEmpty()
                "time_pattern" -> listOfNotNull(s("hours")?.let { "h=$it" }, s("minutes")?.let { "m=$it" }, s("seconds")?.let { "s=$it" }).joinToString(" ")
                "sun" -> listOfNotNull(s("event"), s("offset")).joinToString(" ")
                "event" -> s("event_type").orEmpty()
                "homeassistant" -> s("event").orEmpty()
                "template" -> s("value_template").orEmpty()
                "calendar" -> listOfNotNull(s("entity_id"), s("event")).joinToString(" ")
                "webhook" -> s("webhook_id").orEmpty()
                "device" -> listOfNotNull(s("entity_id"), s("type")).joinToString(" ")
                else -> ""
            }
            BlockKind.CONDITION -> when (b.type) {
                "state" -> listOfNotNull(s("entity_id"), s("state")?.let { "= $it" }).joinToString(" ")
                "numeric_state" -> listOfNotNull(s("entity_id"), s("above")?.let { "> $it" }, s("below")?.let { "< $it" }).joinToString(" ")
                "time" -> listOfNotNull(s("after")?.let { "after $it" }, s("before")?.let { "before $it" }, s("weekday")).joinToString(" ")
                "sun" -> listOfNotNull(s("after")?.let { "after $it" }, s("before")?.let { "before $it" }).joinToString(" ")
                "template" -> s("value_template").orEmpty()
                "and", "or", "not" -> "${b.slots.firstOrNull()?.blocks?.size ?: 0}"
                "trigger" -> s("id").orEmpty()
                "device" -> listOfNotNull(s("entity_id"), s("type")).joinToString(" ")
                else -> ""
            }
            BlockKind.ACTION -> when (b.type) {
                "service" -> listOfNotNull(s("action") ?: s("service"), (f["target"] as? JsonObject)?.get("entity_id")?.let(::text) ?: s("entity_id")).joinToString(" · ")
                "delay" -> s("delay").orEmpty()
                "wait_template" -> s("wait_template").orEmpty()
                "wait_for_trigger" -> listOfNotNull(s("timeout")?.let { "timeout $it" }).joinToString()
                "repeat" -> BlockCatalog.repeatMode(b)?.let { m -> "$m ${(f["repeat"] as? JsonObject)?.get(m)?.takeIf { it is JsonPrimitive }?.let(::text).orEmpty()}".trim() }.orEmpty()
                "variables" -> (f["variables"] as? JsonObject)?.keys?.joinToString().orEmpty()
                "stop" -> s("stop").orEmpty()
                "event" -> s("event").orEmpty()
                "scene" -> s("scene").orEmpty()
                "condition" -> s("condition").orEmpty()
                else -> ""
            }
            else -> ""
        }
    }

    private fun text(e: JsonElement): String = when (e) {
        is JsonPrimitive -> e.content
        is JsonArray -> e.joinToString(", ") { text(it) }
        is JsonObject -> e.entries.joinToString(", ") { "${it.key}: ${text(it.value)}" }
        else -> ""
    }
}
