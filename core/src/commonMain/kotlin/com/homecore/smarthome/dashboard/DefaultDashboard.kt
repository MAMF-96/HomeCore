package com.homecore.smarthome.dashboard

import com.homecore.smarthome.entity.EntityState
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Builds the dashboard shown when none was saved (HA's auto-generated "Overview"), from the current entities:
 *
 * - view **Overview** (`sections`): one section per area (heading + a card per entity), then one section per domain
 *   for entities without an area. Cards follow the domain: camera → picture-entity, climate → thermostat,
 *   media_player → media-control, weather → weather-forecast, calendar → calendar, everything else → tile.
 * - view **Automations** (`masonry`): entities cards for automations, scripts, scenes and helpers, when there are any.
 *
 * Hidden entities and internal domains (`sun`, `zone`, `update`, `persistent_notification`) are left out.
 */
object DefaultDashboard {
    private val SKIP = setOf("zone", "update", "persistent_notification", "sun", "event", "image", "tts", "stt", "conversation", "wake_word", "assist_satellite")
    private val CONTROL_VIEW = setOf("automation", "script", "scene", "input_boolean", "input_number", "input_select", "input_text", "input_datetime", "input_button", "counter", "timer", "schedule")
    private val DOMAIN_ORDER = listOf(
        "weather", "alarm_control_panel", "climate", "light", "switch", "fan", "cover", "lock", "media_player", "camera",
        "vacuum", "sensor", "binary_sensor", "calendar", "device_tracker", "person",
    )
    private val DOMAIN_TITLES = mapOf(
        "light" to "Lights", "switch" to "Switches", "climate" to "Climate", "sensor" to "Sensors", "binary_sensor" to "Binary sensors",
        "camera" to "Cameras", "media_player" to "Media", "weather" to "Weather", "calendar" to "Calendars", "cover" to "Covers",
        "fan" to "Fans", "lock" to "Locks", "vacuum" to "Vacuums", "person" to "People", "device_tracker" to "Trackers",
        "automation" to "Automations", "script" to "Scripts", "scene" to "Scenes",
    )

    fun titleOfDomain(domain: String): String = DOMAIN_TITLES[domain] ?: domain.replace('_', ' ').replaceFirstChar { it.uppercase() }

    /**
     * [areaOf] maps an entity id to its area id (entity registry, else its device's area); [areaNames] maps area ids to
     * names; [hidden] are entity ids to leave out.
     */
    fun generate(
        states: Map<String, EntityState>,
        areaOf: (String) -> String? = { null },
        areaNames: Map<String, String> = emptyMap(),
        hidden: Set<String> = emptySet(),
        title: String = "Home",
    ): LovelaceConfig {
        val visible = states.values.filter { it.entityId !in hidden && it.domain !in SKIP }
        val (control, main) = visible.partition { it.domain in CONTROL_VIEW }

        val byArea = main.groupBy { areaOf(it.entityId)?.takeIf { a -> a in areaNames } }
        val sections = ArrayList<LovelaceSection>()
        byArea.filterKeys { it != null }.entries
            .sortedBy { areaNames[it.key]!!.lowercase() }
            .forEach { (areaId, list) -> sections += section(areaNames[areaId]!!, list, areaIcon(areaNames[areaId]!!)) }
        byArea[null].orEmpty().groupBy { it.domain }.entries
            .sortedBy { domainRank(it.key) }
            .forEach { (domain, list) -> sections += section(titleOfDomain(domain), list, null) }

        val views = ArrayList<LovelaceView>()
        views += LovelaceView(title = "Overview", path = "overview", icon = "mdi:home", type = ViewTypes.SECTIONS, sections = sections)
        if (control.isNotEmpty()) {
            views += LovelaceView(
                title = "Automations", path = "automations", icon = "mdi:robot", type = ViewTypes.MASONRY,
                cards = control.groupBy { it.domain }.entries.sortedBy { it.key }.map { (domain, list) ->
                    obj("type" to str("entities"), "title" to str(titleOfDomain(domain)),
                        "entities" to JsonArray(list.sortedBy { nameOf(it).lowercase() }.map { str(it.entityId) }))
                },
            )
        }
        return LovelaceConfig(title = title, views = views)
    }

    private fun section(title: String, list: List<EntityState>, icon: String?): LovelaceSection {
        val sorted = list.sortedWith(compareBy<EntityState> { domainRank(it.domain) }.thenBy { nameOf(it).lowercase() })
        val cards = ArrayList<JsonObject>()
        cards += obj(*listOfNotNull("type" to str("heading"), "heading" to str(title), icon?.let { "icon" to str(it) }).toTypedArray())
        sorted.forEach { cards += cardFor(it) }
        return LovelaceSection(type = "grid", cards = cards)
    }

    /** The card the generator uses for one entity. */
    fun cardFor(s: EntityState): JsonObject = when (s.domain) {
        "camera" -> obj("type" to str("picture-entity"), "entity" to str(s.entityId), "camera_view" to str("auto"))
        "climate" -> obj("type" to str("thermostat"), "entity" to str(s.entityId))
        "media_player" -> obj("type" to str("media-control"), "entity" to str(s.entityId))
        "weather" -> obj("type" to str("weather-forecast"), "entity" to str(s.entityId), "forecast_type" to str("daily"))
        "calendar" -> obj("type" to str("calendar"), "entities" to JsonArray(listOf(str(s.entityId))))
        else -> obj("type" to str("tile"), "entity" to str(s.entityId))
    }

    private fun domainRank(d: String) = DOMAIN_ORDER.indexOf(d).let { if (it < 0) DOMAIN_ORDER.size else it }

    private fun nameOf(s: EntityState) = (s.attributes["friendly_name"] as? JsonPrimitive)?.content ?: s.entityId

    private fun areaIcon(name: String): String? {
        val n = name.lowercase()
        return when {
            "living" in n || "lounge" in n -> "mdi:sofa"
            "kitchen" in n -> "mdi:silverware-fork-knife"
            "bed" in n -> "mdi:bed"
            "bath" in n -> "mdi:shower"
            "office" in n || "study" in n -> "mdi:desk"
            "garage" in n -> "mdi:garage"
            "garden" in n || "outdoor" in n || "yard" in n -> "mdi:tree"
            else -> null
        }
    }

    private fun str(s: String) = JsonPrimitive(s)
    private fun obj(vararg pairs: Pair<String, JsonElement>) = JsonObject(linkedMapOf(*pairs))
}
