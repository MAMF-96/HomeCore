package com.homecore.smarthome.dashboard

import com.homecore.smarthome.entity.StateMachine
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull

/** What kind of value a card option holds; the editor renders one form control per kind. */
enum class FieldKind {
    /** One entity id; [CardField.domains] narrows the picker. */
    ENTITY,
    /** A list of entity ids (or `{entity, name}` rows). */
    ENTITIES,
    STRING,
    /** Multi-line text rendered by the template engine (markdown `content`). */
    TEMPLATE,
    NUMBER,
    BOOLEAN,
    /** One of [CardField.options]. */
    SELECT,
    /** An `mdi:` / `lucide:` icon name. */
    ICON,
    /** Nested cards (stacks, grid): edited in place as cards. */
    CARDS,
    /** One nested card (conditional). */
    CARD,
    /** Anything else (conditions, tap_action, severity): edited as YAML. */
    YAML,
}

data class CardField(
    val key: String,
    val kind: FieldKind,
    val required: Boolean = false,
    val options: List<String> = emptyList(),
    val domains: Set<String> = emptySet(),
    val min: Double? = null,
    val max: Double? = null,
    /** Shown in the form when the option is not set. */
    val default: JsonElement? = null,
)

/** One card type the dashboard can render and the editor can add. */
data class CardType(
    val type: String,
    /** Group in the card picker. */
    val category: String,
    val fields: List<CardField>,
    /** Default width out of 12 grid columns (HA `grid_options.columns`). */
    val defaultColumns: Int,
    /** Entity domains this card suits best: the picker suggests an entity of one of these for the new card. */
    val suggestedDomains: Set<String> = emptySet(),
)

/** A problem in a card config. [path] is a dotted path from the card (`entities[2]`, `cards[0].entity`). */
data class CardIssue(val path: String, val message: String, val severity: Severity = Severity.ERROR) {
    enum class Severity { ERROR, WARNING }
}

/**
 * The card catalog: every supported card type with the schema of its options. The editor builds its forms from
 * these, validation ([validate]) checks configs against them, and [newCard] makes a sensible starting config.
 * Unknown card types are not errors: they render as a placeholder and round-trip untouched.
 */
object CardSchemas {
    private val TAP_ACTIONS = listOf("more-info", "toggle", "call-service", "perform-action", "navigate", "url", "none")
    private val CONTROLLABLE = setOf(
        "light", "switch", "fan", "input_boolean", "cover", "lock", "climate", "media_player", "scene", "script", "automation", "button", "input_button",
        "valve", "humidifier", "water_heater", "vacuum", "lawn_mower", "siren", "select", "number", "text", "update",
    )

    private fun f(key: String, kind: FieldKind, required: Boolean = false, options: List<String> = emptyList(), domains: Set<String> = emptySet(), min: Double? = null, max: Double? = null, default: JsonElement? = null) =
        CardField(key, kind, required, options, domains, min, max, default)

    private val common = listOf(f("grid_options", FieldKind.YAML), f("visibility", FieldKind.YAML))

    val types: List<CardType> = listOf(
        CardType("tile", "entity", listOf(
            f("entity", FieldKind.ENTITY, required = true), f("name", FieldKind.STRING), f("icon", FieldKind.ICON),
            f("color", FieldKind.STRING), f("show_entity_picture", FieldKind.BOOLEAN), f("vertical", FieldKind.BOOLEAN),
            f("hide_state", FieldKind.BOOLEAN), f("tap_action", FieldKind.YAML), f("features", FieldKind.YAML),
        ) + common, 6),
        CardType("button", "entity", listOf(
            f("entity", FieldKind.ENTITY), f("name", FieldKind.STRING), f("icon", FieldKind.ICON),
            f("show_name", FieldKind.BOOLEAN, default = JsonPrimitive(true)), f("show_icon", FieldKind.BOOLEAN, default = JsonPrimitive(true)),
            f("show_state", FieldKind.BOOLEAN), f("tap_action", FieldKind.YAML),
        ) + common, 3, CONTROLLABLE),
        CardType("entities", "entity", listOf(
            f("entities", FieldKind.ENTITIES, required = true), f("title", FieldKind.STRING), f("icon", FieldKind.ICON),
            f("show_header_toggle", FieldKind.BOOLEAN), f("state_color", FieldKind.BOOLEAN),
        ) + common, 12),
        CardType("glance", "entity", listOf(
            f("entities", FieldKind.ENTITIES, required = true), f("title", FieldKind.STRING),
            f("show_name", FieldKind.BOOLEAN, default = JsonPrimitive(true)), f("show_state", FieldKind.BOOLEAN, default = JsonPrimitive(true)),
            f("columns", FieldKind.NUMBER, min = 1.0, max = 12.0),
        ) + common, 12),
        CardType("light", "control", listOf(
            f("entity", FieldKind.ENTITY, required = true, domains = setOf("light")), f("name", FieldKind.STRING), f("icon", FieldKind.ICON),
        ) + common, 6, setOf("light")),
        CardType("thermostat", "control", listOf(
            f("entity", FieldKind.ENTITY, required = true, domains = setOf("climate", "water_heater")), f("name", FieldKind.STRING),
        ) + common, 6, setOf("climate")),
        CardType("alarm-panel", "control", listOf(
            f("entity", FieldKind.ENTITY, required = true, domains = setOf("alarm_control_panel")), f("name", FieldKind.STRING),
            f("states", FieldKind.YAML),
        ) + common, 6, setOf("alarm_control_panel")),
        CardType("media-control", "control", listOf(
            f("entity", FieldKind.ENTITY, required = true, domains = setOf("media_player")), f("name", FieldKind.STRING),
        ) + common, 12, setOf("media_player")),
        CardType("gauge", "data", listOf(
            f("entity", FieldKind.ENTITY, required = true, domains = setOf("sensor", "input_number", "number", "counter")), f("name", FieldKind.STRING),
            f("unit", FieldKind.STRING), f("min", FieldKind.NUMBER, default = JsonPrimitive(0)), f("max", FieldKind.NUMBER, default = JsonPrimitive(100)),
            f("needle", FieldKind.BOOLEAN), f("severity", FieldKind.YAML),
        ) + common, 6, setOf("sensor")),
        CardType("sensor", "data", listOf(
            f("entity", FieldKind.ENTITY, required = true, domains = setOf("sensor", "binary_sensor", "counter", "input_number", "number")), f("name", FieldKind.STRING),
            f("icon", FieldKind.ICON), f("graph", FieldKind.SELECT, options = listOf("none", "line")),
            f("hours_to_show", FieldKind.NUMBER, min = 1.0, max = 744.0, default = JsonPrimitive(24)), f("unit", FieldKind.STRING),
        ) + common, 6, setOf("sensor")),
        CardType("history-graph", "data", listOf(
            f("entities", FieldKind.ENTITIES, required = true), f("title", FieldKind.STRING),
            f("hours_to_show", FieldKind.NUMBER, min = 1.0, max = 744.0, default = JsonPrimitive(24)),
        ) + common, 12, setOf("sensor")),
        CardType("picture-entity", "media", listOf(
            f("entity", FieldKind.ENTITY, required = true), f("camera_image", FieldKind.ENTITY, domains = setOf("camera")),
            f("image", FieldKind.STRING), f("name", FieldKind.STRING), f("show_name", FieldKind.BOOLEAN, default = JsonPrimitive(true)),
            f("show_state", FieldKind.BOOLEAN, default = JsonPrimitive(true)), f("camera_view", FieldKind.SELECT, options = listOf("auto", "live")),
            f("aspect_ratio", FieldKind.STRING),
        ) + common, 12, setOf("camera")),
        CardType("weather-forecast", "data", listOf(
            f("entity", FieldKind.ENTITY, required = true, domains = setOf("weather")), f("name", FieldKind.STRING),
            f("show_current", FieldKind.BOOLEAN, default = JsonPrimitive(true)), f("show_forecast", FieldKind.BOOLEAN, default = JsonPrimitive(true)),
            f("forecast_type", FieldKind.SELECT, options = listOf("daily", "hourly", "twice_daily")),
        ) + common, 12, setOf("weather")),
        CardType("calendar", "data", listOf(
            f("entities", FieldKind.ENTITIES, required = true), f("title", FieldKind.STRING),
            f("initial_view", FieldKind.SELECT, options = listOf("listWeek", "dayGridMonth", "dayGridDay")),
        ) + common, 12, setOf("calendar")),
        CardType("markdown", "other", listOf(
            f("content", FieldKind.TEMPLATE, required = true), f("title", FieldKind.STRING),
            f("text_only", FieldKind.BOOLEAN),
        ) + common, 12),
        CardType("map", "other", listOf(
            f("entities", FieldKind.ENTITIES), f("title", FieldKind.STRING),
            f("default_zoom", FieldKind.NUMBER, min = 0.0, max = 20.0), f("hours_to_show", FieldKind.NUMBER, min = 0.0),
        ) + common, 12, setOf("device_tracker", "person", "zone")),
        CardType("logbook", "data", listOf(
            f("entities", FieldKind.ENTITIES), f("title", FieldKind.STRING),
            f("hours_to_show", FieldKind.NUMBER, min = 1.0, max = 744.0, default = JsonPrimitive(24)),
        ) + common, 12),
        CardType("statistics-graph", "data", listOf(
            f("entities", FieldKind.ENTITIES, required = true), f("title", FieldKind.STRING),
            f("period", FieldKind.SELECT, options = listOf("5minute", "hour", "day", "week", "month"), default = JsonPrimitive("hour")),
            f("days_to_show", FieldKind.NUMBER, min = 1.0, max = 400.0, default = JsonPrimitive(7)),
            f("chart_type", FieldKind.SELECT, options = listOf("line", "bar")),
        ) + common, 12, setOf("sensor")),
        CardType("energy-summary", "data", listOf(
            f("title", FieldKind.STRING),
            f("period", FieldKind.SELECT, options = listOf("day", "week", "month"), default = JsonPrimitive("day")),
        ) + common, 12),
        CardType("heading", "other", listOf(
            f("heading", FieldKind.STRING, required = true), f("icon", FieldKind.ICON),
            f("heading_style", FieldKind.SELECT, options = listOf("title", "subtitle")),
        ), 12),
        CardType("conditional", "layout", listOf(
            f("conditions", FieldKind.YAML, required = true), f("card", FieldKind.CARD, required = true),
        ) + common, 12),
        CardType("horizontal-stack", "layout", listOf(f("title", FieldKind.STRING), f("cards", FieldKind.CARDS, required = true)) + common, 12),
        CardType("vertical-stack", "layout", listOf(f("title", FieldKind.STRING), f("cards", FieldKind.CARDS, required = true)) + common, 12),
        CardType("grid", "layout", listOf(
            f("title", FieldKind.STRING), f("columns", FieldKind.NUMBER, min = 1.0, max = 12.0, default = JsonPrimitive(3)),
            f("square", FieldKind.BOOLEAN, default = JsonPrimitive(true)), f("cards", FieldKind.CARDS, required = true),
        ) + common, 12),
    )

    private val byType = types.associateBy { it.type }

    /** Card types in the order the picker shows them. */
    val categories: List<String> = listOf("entity", "control", "data", "media", "layout", "other")

    fun forType(type: String?): CardType? = type?.let { byType[it] }

    fun isKnown(type: String?): Boolean = forType(type) != null

    /** Default width (out of 12) of a card, honouring `grid_options.columns` (`full` = 12). */
    fun columnsOf(card: JsonObject): Int {
        val opt = (card["grid_options"] as? JsonObject)?.get("columns") as? JsonPrimitive
        val explicit = when {
            opt == null -> null
            opt.isString && opt.content == "full" -> 12
            else -> opt.intOrNull ?: opt.doubleOrNull?.toInt()
        }
        return (explicit ?: forType(card.str("type"))?.defaultColumns ?: 12).coerceIn(1, 12)
    }

    /** [card] with `grid_options.columns` set to [columns] (1–12); the default width removes the override. */
    fun withColumns(card: JsonObject, columns: Int): JsonObject {
        val c = columns.coerceIn(1, 12)
        val grid = (card["grid_options"] as? JsonObject).orEmpty().toMutableMap()
        if (c == (forType(card.str("type"))?.defaultColumns ?: 12)) grid.remove("columns") else grid["columns"] = JsonPrimitive(c)
        val out = card.toMutableMap()
        if (grid.isEmpty()) out.remove("grid_options") else out["grid_options"] = JsonObject(grid)
        return JsonObject(out)
    }

    /** A new card of [type], filled with [entities] where it takes entities (the first one fitting its domains). */
    fun newCard(type: String, entities: List<String> = emptyList()): JsonObject {
        val t = forType(type) ?: return JsonObject(mapOf("type" to JsonPrimitive(type)))
        val fit = entities.filter { t.suggestedDomains.isEmpty() || it.substringBefore('.') in t.suggestedDomains }.ifEmpty { entities }
        val m = LinkedHashMap<String, JsonElement>()
        m["type"] = JsonPrimitive(type)
        for (field in t.fields.filter { it.required }) when (field.kind) {
            FieldKind.ENTITY -> (fit.firstOrNull { field.domains.isEmpty() || it.substringBefore('.') in field.domains } ?: fit.firstOrNull())
                ?.let { m[field.key] = JsonPrimitive(it) }
            FieldKind.ENTITIES -> m[field.key] = JsonArray(fit.take(3).map(::JsonPrimitive))
            FieldKind.TEMPLATE -> m[field.key] = JsonPrimitive("## Hello\nThe sun is {{ states('sun.sun') }}.")
            FieldKind.STRING -> m[field.key] = JsonPrimitive(type.replaceFirstChar { it.uppercase() })
            FieldKind.CARDS -> m[field.key] = JsonArray(fit.take(2).map { e ->
                JsonObject(mapOf("type" to JsonPrimitive("tile"), "entity" to JsonPrimitive(e)))
            })
            FieldKind.CARD -> m[field.key] = JsonObject(buildMap {
                put("type", JsonPrimitive("tile")); fit.firstOrNull()?.let { put("entity", JsonPrimitive(it)) }
            })
            FieldKind.YAML -> if (field.key == "conditions") m[field.key] = JsonArray(listOfNotNull(fit.firstOrNull()?.let { e ->
                JsonObject(mapOf("condition" to JsonPrimitive("state"), "entity" to JsonPrimitive(e), "state" to JsonPrimitive("on")))
            }))
            else -> Unit
        }
        return JsonObject(m)
    }

    /**
     * Checks [card] against its schema: required options, value kinds, entity id syntax, ranges, select options,
     * and nested cards. With [knownEntities], entities that do not exist are reported as warnings.
     */
    fun validate(card: JsonObject, knownEntities: Set<String>? = null): List<CardIssue> {
        val issues = ArrayList<CardIssue>()
        validateInto(card, "", knownEntities, issues, 0)
        return issues
    }

    private fun validateInto(card: JsonObject, prefix: String, known: Set<String>?, out: MutableList<CardIssue>, depth: Int) {
        fun p(k: String) = if (prefix.isEmpty()) k else "$prefix.$k"
        if (depth > Lovelace.MAX_DEPTH) { out += CardIssue(prefix, "Cards nested too deep"); return }
        val type = card.str("type")
        if (type == null) { out += CardIssue(p("type"), "Card needs a type"); return }
        val schema = forType(type)
        if (schema == null) {
            out += CardIssue(p("type"), "Unknown card type '$type' (kept as is, shown as a placeholder)", CardIssue.Severity.WARNING)
            return
        }
        for (field in schema.fields) {
            val v = card[field.key]
            if (v == null || v is JsonNull) {
                if (field.required) out += CardIssue(p(field.key), "${field.key} is required")
                continue
            }
            when (field.kind) {
                FieldKind.ENTITY -> checkEntity(v, p(field.key), field, known, out)
                FieldKind.ENTITIES -> {
                    if (v !is JsonArray) { out += CardIssue(p(field.key), "${field.key} must be a list"); continue }
                    if (field.required && v.isEmpty()) out += CardIssue(p(field.key), "${field.key} needs at least one entity")
                    v.forEachIndexed { i, row ->
                        val at = "${p(field.key)}[$i]"
                        when (row) {
                            is JsonPrimitive -> checkEntity(row, at, field, known, out)
                            is JsonObject -> when {
                                row.str("entity") != null -> checkEntity(row["entity"]!!, "$at.entity", field, known, out)
                                row.str("type") != null -> Unit // special rows: section, divider, button, weblink, attribute
                                else -> out += CardIssue(at, "Row needs an entity or a type")
                            }
                            else -> out += CardIssue(at, "Row must be an entity id or a mapping")
                        }
                    }
                }
                FieldKind.STRING, FieldKind.ICON -> if (v !is JsonPrimitive || !v.isString) out += CardIssue(p(field.key), "${field.key} must be text")
                FieldKind.TEMPLATE -> if (v !is JsonPrimitive || !v.isString) out += CardIssue(p(field.key), "${field.key} must be text")
                    else if (v.content.length > 64_000) out += CardIssue(p(field.key), "${field.key} is too long")
                FieldKind.NUMBER -> {
                    val n = (v as? JsonPrimitive)?.let { if (it.isString) it.content.toDoubleOrNull() else it.doubleOrNull }
                    if (n == null) out += CardIssue(p(field.key), "${field.key} must be a number")
                    else {
                        if (field.min != null && n < field.min) out += CardIssue(p(field.key), "${field.key} must be at least ${num(field.min)}")
                        if (field.max != null && n > field.max) out += CardIssue(p(field.key), "${field.key} must be at most ${num(field.max)}")
                    }
                }
                FieldKind.BOOLEAN -> if ((v as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull == null) out += CardIssue(p(field.key), "${field.key} must be true or false")
                FieldKind.SELECT -> if (v !is JsonPrimitive || v.content !in field.options) out += CardIssue(p(field.key), "${field.key} must be one of ${field.options.joinToString()}")
                FieldKind.CARDS -> {
                    if (v !is JsonArray) { out += CardIssue(p(field.key), "${field.key} must be a list of cards"); continue }
                    v.forEachIndexed { i, c ->
                        if (c is JsonObject) validateInto(c, "${p(field.key)}[$i]", known, out, depth + 1)
                        else out += CardIssue("${p(field.key)}[$i]", "Must be a card")
                    }
                }
                FieldKind.CARD -> if (v is JsonObject) validateInto(v, p(field.key), known, out, depth + 1) else out += CardIssue(p(field.key), "${field.key} must be a card")
                FieldKind.YAML -> checkYamlField(field.key, v, p(field.key), out)
            }
        }
        if (type == "gauge") {
            val min = (card["min"] as? JsonPrimitive)?.doubleOrNull ?: 0.0
            val max = (card["max"] as? JsonPrimitive)?.doubleOrNull ?: 100.0
            if (max <= min) out += CardIssue(p("max"), "max must be greater than min")
        }
    }

    private fun checkYamlField(key: String, v: JsonElement, at: String, out: MutableList<CardIssue>) {
        when (key) {
            "conditions" -> if (v !is JsonArray) out += CardIssue(at, "conditions must be a list") else v.forEachIndexed { i, c ->
                val o = c as? JsonObject
                if (o == null || (o.str("condition") == null && o.str("entity") == null)) out += CardIssue("$at[$i]", "Condition needs 'condition' (state, numeric_state, screen, user, and, or) or 'entity'")
            }
            "tap_action", "hold_action", "double_tap_action" -> {
                val action = (v as? JsonObject)?.str("action")
                if (action == null || action !in TAP_ACTIONS) out += CardIssue(at, "action must be one of ${TAP_ACTIONS.joinToString()}")
            }
            "grid_options" -> if (v !is JsonObject) out += CardIssue(at, "grid_options must be a mapping") else {
                val cols = v["columns"] as? JsonPrimitive
                if (cols != null && !(cols.isString && cols.content == "full") && (cols.intOrNull ?: -1) !in 1..12) out += CardIssue("$at.columns", "columns must be 1–12 or full")
            }
            else -> Unit
        }
    }

    private fun checkEntity(v: JsonElement, at: String, field: CardField, known: Set<String>?, out: MutableList<CardIssue>) {
        val id = (v as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (id == null) { out += CardIssue(at, "Must be an entity id"); return }
        if (!StateMachine.isValidEntityId(id)) { out += CardIssue(at, "'$id' is not a valid entity id"); return }
        if (field.domains.isNotEmpty() && id.substringBefore('.') !in field.domains) {
            out += CardIssue(at, "'$id' should be one of: ${field.domains.sorted().joinToString { "$it.*" }}", CardIssue.Severity.WARNING)
        }
        if (known != null && id !in known) out += CardIssue(at, "Entity '$id' does not exist", CardIssue.Severity.WARNING)
    }

    private fun num(d: Double) = if (d == d.toLong().toDouble()) d.toLong().toString() else d.toString()

    /** Validates a whole dashboard: every card of every view and section. Paths start with `views[i]`. */
    fun validate(config: LovelaceConfig, knownEntities: Set<String>? = null): List<CardIssue> = buildList {
        config.views.forEachIndexed { vi, view ->
            view.cards.forEachIndexed { ci, c -> validate(c, knownEntities).forEach { add(it.copy(path = "views[$vi].cards[$ci]" + suffix(it.path))) } }
            view.sections?.forEachIndexed { si, s ->
                s.cards.forEachIndexed { ci, c -> validate(c, knownEntities).forEach { add(it.copy(path = "views[$vi].sections[$si].cards[$ci]" + suffix(it.path))) } }
            }
        }
    }

    private fun suffix(p: String) = if (p.isEmpty()) "" else ".$p"

    private fun JsonObject?.orEmpty(): JsonObject = this ?: JsonObject(emptyMap())
}
