package com.homecore.smarthome.dashboard

import com.homecore.smarthome.yaml.Yaml
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

/** A dashboard config that does not validate (bad YAML/JSON shape). */
class DashboardException(message: String) : Exception(message)

/**
 * One dashboard (HA "Lovelace" config): a title and its views. Cards stay JSON objects, as in Home Assistant, so a
 * config round-trips untouched: keys this model does not know are kept in [extra].
 */
data class LovelaceConfig(
    val title: String? = null,
    val views: List<LovelaceView> = emptyList(),
    val extra: JsonObject = EMPTY,
) {
    fun toJson(): JsonObject = JsonObject(buildMap {
        putAll(extra)
        title?.let { put("title", JsonPrimitive(it)) }
        put("views", JsonArray(views.map { it.toJson() }))
    })

    fun toYaml(): String = Yaml.encode(toJson())

    companion object {
        val EMPTY = JsonObject(emptyMap())
    }
}

/** View layouts. `masonry` (default) holds [LovelaceView.cards]; `sections` holds [LovelaceView.sections]; `panel` shows its first card full size. */
object ViewTypes {
    const val MASONRY = "masonry"
    const val SECTIONS = "sections"
    const val PANEL = "panel"
    const val SIDEBAR = "sidebar"
    val ALL = listOf(MASONRY, SECTIONS, PANEL, SIDEBAR)
}

data class LovelaceView(
    val title: String? = null,
    val path: String? = null,
    val icon: String? = null,
    /** null = masonry (HA's default). */
    val type: String? = null,
    val cards: List<JsonObject> = emptyList(),
    /** Only for `type: sections`. */
    val sections: List<LovelaceSection>? = null,
    val maxColumns: Int? = null,
    val extra: JsonObject = LovelaceConfig.EMPTY,
) {
    val effectiveType: String get() = type ?: if (sections != null) ViewTypes.SECTIONS else ViewTypes.MASONRY

    fun toJson(): JsonObject = JsonObject(buildMap {
        putAll(extra)
        title?.let { put("title", JsonPrimitive(it)) }
        path?.let { put("path", JsonPrimitive(it)) }
        icon?.let { put("icon", JsonPrimitive(it)) }
        type?.let { put("type", JsonPrimitive(it)) }
        maxColumns?.let { put("max_columns", JsonPrimitive(it)) }
        if (cards.isNotEmpty() || sections == null) put("cards", JsonArray(cards))
        sections?.let { s -> put("sections", JsonArray(s.map { it.toJson() })) }
    })
}

/** A section of a `sections` view (HA `type: grid`), with its own cards. A `heading` card usually titles it. */
data class LovelaceSection(
    val type: String? = "grid",
    val title: String? = null,
    val cards: List<JsonObject> = emptyList(),
    val columnSpan: Int? = null,
    val extra: JsonObject = LovelaceConfig.EMPTY,
) {
    fun toJson(): JsonObject = JsonObject(buildMap {
        putAll(extra)
        type?.let { put("type", JsonPrimitive(it)) }
        title?.let { put("title", JsonPrimitive(it)) }
        columnSpan?.let { put("column_span", JsonPrimitive(it)) }
        put("cards", JsonArray(cards))
    })
}

/**
 * Parsing and export of dashboards: JSON (HomeCore's storage format, HA's `.storage/lovelace` `data.config` shape)
 * and the HA Lovelace YAML subset (`ui-lovelace.yaml`, the raw configuration editor). Lenient like HA: a top-level
 * list is read as the views, a config without `views` but with `cards` becomes one view, and a card given as a bare
 * string is ignored with a warning in [ParseResult.warnings].
 */
object Lovelace {
    /** Cap against pathological imports. */
    const val MAX_CARDS = 2_000
    const val MAX_DEPTH = 12

    private val json = Json { prettyPrint = false }

    data class ParseResult(val config: LovelaceConfig, val warnings: List<String>)

    fun fromYaml(text: String): ParseResult {
        val element = try {
            Yaml.parseAny(text)
        } catch (e: Exception) {
            throw DashboardException(e.message ?: "Invalid YAML")
        }
        return parse(element)
    }

    fun fromJsonText(text: String): ParseResult = parse(
        try { json.parseToJsonElement(text) } catch (e: Exception) { throw DashboardException("Invalid JSON: ${e.message}") }
    )

    fun parse(e: JsonElement): ParseResult {
        val warnings = ArrayList<String>()
        val root: JsonObject = when (e) {
            is JsonObject -> when {
                // HA storage wrapper: {"version":1,"key":"lovelace","data":{"config":{...}}}
                (e["data"] as? JsonObject)?.get("config") is JsonObject -> (e["data"] as JsonObject)["config"] as JsonObject
                "views" !in e && "cards" in e -> JsonObject(mapOf("views" to JsonArray(listOf(e))))
                else -> e
            }
            is JsonArray -> JsonObject(mapOf("views" to e))
            JsonNull -> JsonObject(emptyMap())
            else -> throw DashboardException("A dashboard must be a mapping with views")
        }
        val viewsEl = root["views"]
        val views = when (viewsEl) {
            null, JsonNull -> emptyList()
            is JsonArray -> viewsEl.mapIndexedNotNull { i, v ->
                (v as? JsonObject)?.let { view(it, warnings, "views[$i]") } ?: run { warnings += "views[$i] is not a mapping; ignored"; null }
            }
            else -> throw DashboardException("views must be a list")
        }
        var count = 0
        views.forEach { v -> count += countCards(v.cards, 0) + (v.sections?.sumOf { countCards(it.cards, 0) } ?: 0) }
        if (count > MAX_CARDS) throw DashboardException("Too many cards ($count > $MAX_CARDS)")
        return ParseResult(
            LovelaceConfig(title = root.str("title"), views = views, extra = root.extraOf(typed = setOf("title"), always = setOf("views"))),
            warnings,
        )
    }

    private fun view(o: JsonObject, warnings: MutableList<String>, at: String): LovelaceView {
        val sectionsEl = o["sections"]
        val sections = when (sectionsEl) {
            null, JsonNull -> null
            is JsonArray -> sectionsEl.mapIndexedNotNull { i, s ->
                (s as? JsonObject)?.let { section(it, warnings, "$at.sections[$i]") } ?: run { warnings += "$at.sections[$i] is not a mapping; ignored"; null }
            }
            else -> throw DashboardException("$at.sections must be a list")
        }
        return LovelaceView(
            title = o.str("title"),
            path = o.str("path"),
            icon = o.str("icon"),
            type = o.str("type"),
            cards = cards(o["cards"], warnings, "$at.cards", 0),
            sections = sections,
            maxColumns = (o["max_columns"] as? JsonPrimitive)?.intOrNull,
            // Non-string scalars (e.g. a numeric title) are not read as the field, so they stay in extra and round-trip.
            extra = o.extraOf(typed = setOf("title", "path", "icon", "type"), always = setOf("cards", "sections", "max_columns")),
        )
    }

    private fun section(o: JsonObject, warnings: MutableList<String>, at: String): LovelaceSection = LovelaceSection(
        type = o.str("type"),
        title = o.str("title"),
        cards = cards(o["cards"], warnings, "$at.cards", 0),
        columnSpan = (o["column_span"] as? JsonPrimitive)?.intOrNull,
        extra = o.extraOf(typed = setOf("type", "title"), always = setOf("cards", "column_span")),
    )

    private fun cards(e: JsonElement?, warnings: MutableList<String>, at: String, depth: Int): List<JsonObject> {
        if (depth > MAX_DEPTH) throw DashboardException("$at: cards nested too deep")
        return when (e) {
            null, JsonNull -> emptyList()
            is JsonArray -> e.mapIndexedNotNull { i, c ->
                val o = c as? JsonObject
                if (o == null) { warnings += "$at[$i] is not a card mapping; ignored"; return@mapIndexedNotNull null }
                if (o.str("type") == null) { warnings += "$at[$i] has no type; ignored"; return@mapIndexedNotNull null }
                // Validate nested cards too (stacks, grids, conditional).
                (o["cards"] as? JsonArray)?.let { cards(it, warnings, "$at[$i].cards", depth + 1) }
                (o["card"] as? JsonObject)?.let { cards(JsonArray(listOf(it)), warnings, "$at[$i].card", depth + 1) }
                o
            }
            else -> throw DashboardException("$at must be a list")
        }
    }

    /** Cards in [list] including nested ones; nesting past [MAX_DEPTH] is rejected like in [cards]. */
    private fun countCards(list: List<JsonObject>, depth: Int): Int {
        if (depth > MAX_DEPTH) throw DashboardException("Cards nested too deep")
        return list.sumOf { c ->
            1 + ((c["cards"] as? JsonArray)?.filterIsInstance<JsonObject>()?.let { countCards(it, depth + 1) } ?: 0) +
                ((c["card"] as? JsonObject)?.let { countCards(listOf(it), depth + 1) } ?: 0)
        }
    }

    fun toJsonText(config: LovelaceConfig, pretty: Boolean = false): String =
        (if (pretty) Json { prettyPrint = true } else json).encodeToString(JsonElement.serializer(), config.toJson())

    /** Entity ids a card refers to (its own `entity`, `entities`, and nested cards), in order, without duplicates. */
    fun entitiesOf(card: JsonObject): List<String> {
        val out = LinkedHashSet<String>()
        fun walk(c: JsonObject, depth: Int) {
            if (depth > MAX_DEPTH) return
            c.str("entity")?.let(out::add)
            c.str("camera_image")?.let(out::add)
            when (val es = c["entities"]) {
                is JsonArray -> es.forEach { e ->
                    when (e) {
                        is JsonPrimitive -> if (e.isString) out += e.content
                        is JsonObject -> e.str("entity")?.let(out::add)
                        else -> Unit
                    }
                }
                else -> Unit
            }
            (c["cards"] as? JsonArray)?.forEach { (it as? JsonObject)?.let { n -> walk(n, depth + 1) } }
            (c["card"] as? JsonObject)?.let { walk(it, depth + 1) }
        }
        walk(card, 0)
        return out.toList()
    }
}

internal fun JsonObject.str(k: String): String? = (this[k] as? JsonPrimitive)?.takeIf { it.isString }?.content

/**
 * The keys kept in `extra`: everything except [always] (read into the model in full) and the [typed] keys that hold a
 * string (read into their field). A non-string value of a typed key, e.g. a numeric title, stays here and round-trips.
 */
private fun JsonObject.extraOf(typed: Set<String>, always: Set<String>): JsonObject =
    JsonObject(filterKeys { k -> k !in always && !(k in typed && str(k) != null) })
