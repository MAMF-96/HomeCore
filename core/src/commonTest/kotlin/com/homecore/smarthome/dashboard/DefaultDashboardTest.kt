package com.homecore.smarthome.dashboard

import com.homecore.smarthome.entity.EntityState
import kotlinx.datetime.Instant
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DefaultDashboardTest {
    private val t = Instant.fromEpochSeconds(0)
    private fun st(id: String, state: String = "on", name: String? = null) =
        EntityState(id, state, JsonObject(listOfNotNull(name?.let { "friendly_name" to JsonPrimitive(it) }).toMap()), t, t)

    @Test fun groupsByAreaThenDomain() {
        val states = listOf(
            st("light.kitchen", name = "Kitchen light"), st("switch.kettle", name = "Kettle"), st("climate.bedroom", "cool"),
            st("camera.porch", "idle"), st("sensor.outside", "12"), st("weather.home", "sunny"), st("media_player.tv", "playing"),
            st("calendar.family", "off"), st("automation.night", "on"), st("script.wake", "off"), st("sun.sun", "above_horizon"),
            st("light.hidden"),
        ).associateBy { it.entityId }
        val areaOf = mapOf("light.kitchen" to "kitchen", "switch.kettle" to "kitchen", "climate.bedroom" to "bedroom", "light.hidden" to "kitchen")
        val cfg = DefaultDashboard.generate(states, { areaOf[it] }, mapOf("kitchen" to "Kitchen", "bedroom" to "Bedroom"), hidden = setOf("light.hidden"))

        assertEquals(listOf("Overview", "Automations"), cfg.views.map { it.title })
        val sections = cfg.views[0].sections!!
        val headings = sections.map { (it.cards[0]["heading"] as JsonPrimitive).content }
        // Areas alphabetically, then domains in display order.
        assertEquals(listOf("Bedroom", "Kitchen", "Weather", "Media", "Cameras", "Sensors", "Calendars"), headings)
        val kitchen = sections[1].cards.drop(1)
        assertEquals(listOf("light.kitchen", "switch.kettle"), kitchen.map { (it["entity"] as JsonPrimitive).content })
        assertEquals("thermostat", (sections[0].cards[1]["type"] as JsonPrimitive).content)
        assertEquals("picture-entity", (sections[4].cards[1]["type"] as JsonPrimitive).content)
        assertEquals("weather-forecast", (sections[2].cards[1]["type"] as JsonPrimitive).content)
        assertEquals("media-control", (sections[3].cards[1]["type"] as JsonPrimitive).content)
        assertEquals("calendar", (sections[6].cards[1]["type"] as JsonPrimitive).content)
        // sun.sun and hidden entities are left out; automations and scripts go to the second view.
        val all = cfg.views.flatMap { v -> v.cards + v.sections.orEmpty().flatMap { it.cards } }.flatMap { Lovelace.entitiesOf(it) }
        assertTrue("sun.sun" !in all && "light.hidden" !in all)
        assertEquals(listOf("Automations", "Scripts"), cfg.views[1].cards.map { (it["title"] as JsonPrimitive).content })
        // The generated dashboard is valid.
        assertEquals(emptyList(), CardSchemas.validate(cfg, states.keys))
    }

    @Test fun emptyHomeGivesAnEmptyOverview() {
        val cfg = DefaultDashboard.generate(emptyMap())
        assertEquals(1, cfg.views.size)
        assertEquals(emptyList(), cfg.views[0].sections)
    }
}
