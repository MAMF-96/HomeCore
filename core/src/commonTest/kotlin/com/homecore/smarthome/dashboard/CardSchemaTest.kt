package com.homecore.smarthome.dashboard

import com.homecore.smarthome.yaml.Yaml
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CardSchemaTest {
    private fun card(yaml: String) = Yaml.parse(yaml) as JsonObject
    private fun errors(c: JsonObject, known: Set<String>? = null) = CardSchemas.validate(c, known).filter { it.severity == CardIssue.Severity.ERROR }

    @Test fun everyTypeHasAValidStarterCard() {
        val entities = listOf("light.kitchen", "climate.hall", "sensor.power", "camera.porch", "weather.home", "media_player.tv", "calendar.family", "switch.fan")
        for (t in CardSchemas.types) {
            val c = CardSchemas.newCard(t.type, entities)
            assertEquals(emptyList(), CardSchemas.validate(c, entities.toSet()).filter { it.severity == CardIssue.Severity.ERROR }, "starter card of ${t.type}: $c")
        }
        // The starter picks an entity of the card's domain.
        assertEquals("climate.hall", CardSchemas.newCard("thermostat", entities)["entity"]!!.let { (it as JsonPrimitive).content })
        assertEquals("camera.porch", CardSchemas.newCard("picture-entity", entities)["entity"]!!.let { (it as JsonPrimitive).content })
        assertTrue(CardSchemas.categories.containsAll(CardSchemas.types.map { it.category }.toSet()))
    }

    @Test fun requiredOptionsAndKinds() {
        assertEquals(listOf("entity"), errors(card("type: tile")).map { it.path })
        assertEquals(listOf("entities"), errors(card("type: entities\nentities: []")).map { it.path })
        assertEquals(listOf("entities"), errors(card("type: entities\nentities: light.a")).map { it.path })
        assertEquals(listOf("entity"), errors(card("type: tile\nentity: Light A")).map { it.path })
        assertEquals(listOf("show_state"), errors(card("type: button\nshow_state: \"yes\"")).map { it.path })
        assertEquals(listOf("hours_to_show"), errors(card("type: sensor\nentity: sensor.a\nhours_to_show: 0")).map { it.path })
        assertEquals(listOf("graph"), errors(card("type: sensor\nentity: sensor.a\ngraph: bars")).map { it.path })
        assertEquals(listOf("max"), errors(card("type: gauge\nentity: sensor.a\nmin: 10\nmax: 5")).map { it.path })
        assertEquals(listOf("tap_action"), errors(card("type: button\ntap_action: {action: explode}")).map { it.path })
        assertEquals(listOf("grid_options.columns"), errors(card("type: tile\nentity: light.a\ngrid_options: {columns: 13}")).map { it.path })
        assertEquals(listOf("type"), errors(card("entity: light.a")).map { it.path })
        assertEquals(listOf("entities[1]"), errors(card("type: glance\nentities: [light.a, {name: x}]")).map { it.path })
        assertEquals(listOf("conditions[0]"), errors(card("type: conditional\nconditions: [{foo: 1}]\ncard: {type: tile, entity: light.a}")).map { it.path })
    }

    @Test fun nestedCardsAreValidatedWithPaths() {
        val c = card("""
            type: vertical-stack
            cards:
              - type: tile
              - type: grid
                cards:
                  - type: button
                    entity: nope
        """.trimIndent())
        assertEquals(listOf("cards[0].entity", "cards[1].cards[0].entity"), errors(c).map { it.path })
    }

    @Test fun warningsForDomainsUnknownEntitiesAndTypes() {
        val w = CardSchemas.validate(card("type: thermostat\nentity: light.a"), setOf("climate.hall"))
        assertEquals(2, w.size)
        assertTrue(w.all { it.severity == CardIssue.Severity.WARNING })
        assertTrue(w.any { "does not exist" in it.message })
        val custom = CardSchemas.validate(card("type: custom:foo"))
        assertEquals(CardIssue.Severity.WARNING, custom.single().severity)
    }

    @Test fun wholeDashboardPaths() {
        val cfg = Lovelace.fromYaml("views:\n  - cards:\n      - {type: tile}\n  - type: sections\n    sections:\n      - cards:\n          - {type: gauge}\n").config
        assertEquals(listOf("views[0].cards[0].entity", "views[1].sections[0].cards[0].entity"), CardSchemas.validate(cfg).map { it.path })
    }

    @Test fun columns() {
        val tile = card("type: tile\nentity: light.a")
        assertEquals(6, CardSchemas.columnsOf(tile))
        assertEquals(12, CardSchemas.columnsOf(card("type: entities\nentities: [light.a]")))
        assertEquals(12, CardSchemas.columnsOf(card("type: custom:x")))
        assertEquals(12, CardSchemas.columnsOf(card("type: tile\ngrid_options: {columns: full}")))
        val wide = CardSchemas.withColumns(tile, 9)
        assertEquals(9, CardSchemas.columnsOf(wide))
        assertEquals(9, (wide["grid_options"]!!.jsonObject["columns"] as JsonPrimitive).content.toInt())
        // Back to the default removes the override entirely.
        assertNull(CardSchemas.withColumns(wide, 6)["grid_options"])
        assertEquals(12, CardSchemas.columnsOf(CardSchemas.withColumns(tile, 40)))
        assertEquals(1, CardSchemas.columnsOf(CardSchemas.withColumns(tile, -2)))
        // Other grid options are kept.
        val rows = card("type: tile\nentity: light.a\ngrid_options: {rows: 2}")
        assertEquals("2", (CardSchemas.withColumns(rows, 3)["grid_options"]!!.jsonObject["rows"] as JsonPrimitive).content)
    }
}
