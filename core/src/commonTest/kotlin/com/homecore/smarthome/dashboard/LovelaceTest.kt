package com.homecore.smarthome.dashboard

import com.homecore.smarthome.yaml.Yaml
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LovelaceTest {
    /** A ui-lovelace.yaml using every supported card type, written the way HA users write it. */
    val haYaml = """
        title: My Home
        views:
          - title: Home
            path: home
            icon: mdi:home
            cards:
              - type: entities
                title: Living room
                show_header_toggle: false
                entities:
                  - light.living_room
                  - entity: switch.fan
                    name: Ceiling fan
                  - type: divider
              - type: tile
                entity: light.kitchen
                grid_options:
                  columns: 6
              - type: button
                entity: switch.coffee
                tap_action:
                  action: toggle
              - type: light
                entity: light.kitchen
              - type: thermostat
                entity: climate.hall
              - type: gauge
                entity: sensor.power
                min: 0
                max: 3000
                severity:
                  green: 0
                  yellow: 1500
                  red: 2500
              - type: sensor
                entity: sensor.temperature
                graph: line
              - type: history-graph
                hours_to_show: 48
                entities: [sensor.temperature, sensor.humidity]
              - type: glance
                entities:
                  - binary_sensor.door
                  - sensor.temperature
              - type: picture-entity
                entity: camera.porch
                camera_view: live
              - type: markdown
                content: |
                  ## Hello {{ user }}
                  It is {{ states('sensor.temperature') }} °C.
              - type: weather-forecast
                entity: weather.home
                forecast_type: daily
              - type: media-control
                entity: media_player.living_room
              - type: calendar
                entities:
                  - calendar.family
              - type: map
                entities: [device_tracker.phone]
              - type: conditional
                conditions:
                  - condition: state
                    entity: binary_sensor.door
                    state: "on"
                card:
                  type: markdown
                  content: The door is open
              - type: horizontal-stack
                cards:
                  - type: button
                    entity: light.a
                  - type: button
                    entity: light.b
              - type: vertical-stack
                cards:
                  - type: grid
                    columns: 2
                    square: false
                    cards:
                      - type: tile
                        entity: light.a
                      - type: tile
                        entity: light.b
              - type: custom:mushroom-card
                entity: light.a
          - title: Rooms
            path: rooms
            type: sections
            max_columns: 3
            sections:
              - type: grid
                cards:
                  - type: heading
                    heading: Kitchen
                  - type: tile
                    entity: light.kitchen
    """.trimIndent()

    @Test fun importsTheHaYamlSubset() {
        val r = Lovelace.fromYaml(haYaml)
        assertEquals(emptyList(), r.warnings)
        val c = r.config
        assertEquals("My Home", c.title)
        assertEquals(2, c.views.size)
        val home = c.views[0]
        assertEquals("home", home.path)
        assertEquals(ViewTypes.MASONRY, home.effectiveType)
        assertEquals(19, home.cards.size)
        assertEquals(
            listOf("entities", "tile", "button", "light", "thermostat", "gauge", "sensor", "history-graph", "glance", "picture-entity",
                "markdown", "weather-forecast", "media-control", "calendar", "map", "conditional", "horizontal-stack", "vertical-stack", "custom:mushroom-card"),
            home.cards.map { it.str("type") },
        )
        // YAML 1.2: the quoted "on" stays a string, the block scalar keeps its newline.
        assertTrue(home.cards[10]["content"]!!.jsonPrimitive.content.endsWith("°C.\n"))
        val rooms = c.views[1]
        assertEquals(ViewTypes.SECTIONS, rooms.effectiveType)
        assertEquals(3, rooms.maxColumns)
        assertEquals(listOf("heading", "tile"), rooms.sections!![0].cards.map { it.str("type") })
        // Every known card validates against its schema (the custom card is only a warning).
        val issues = CardSchemas.validate(c)
        assertEquals(emptyList(), issues.filter { it.severity == CardIssue.Severity.ERROR })
        assertEquals(1, issues.size)
        assertTrue("custom:mushroom-card" in issues[0].message)
    }

    @Test fun jsonRoundTripIsLossless() {
        val original = Yaml.parse(haYaml) as JsonObject
        val parsed = Lovelace.parse(original).config
        assertEquals(original, parsed.toJson())
        // And through text.
        assertEquals(original, Lovelace.fromJsonText(Lovelace.toJsonText(parsed)).config.toJson())
        assertEquals(parsed, Lovelace.fromJsonText(Lovelace.toJsonText(parsed, pretty = true)).config)
    }

    @Test fun yamlExportReimportsIdentically() {
        val parsed = Lovelace.fromYaml(haYaml).config
        val yaml = parsed.toYaml()
        val again = Lovelace.fromYaml(yaml).config
        assertEquals(parsed, again)
        assertEquals(parsed.toJson(), again.toJson())
    }

    @Test fun unknownKeysAreKept() {
        val src = Json.parseToJsonElement(
            """{"title":"T","background":"red","views":[{"title":"V","theme":"dark","badges":[{"entity":"sun.sun"}],"cards":[{"type":"tile","entity":"light.a","features":[{"type":"light-brightness"}]}]}]}"""
        ) as JsonObject
        val c = Lovelace.parse(src).config
        assertEquals("red", c.extra["background"]!!.jsonPrimitive.content)
        assertEquals("dark", c.views[0].extra["theme"]!!.jsonPrimitive.content)
        assertEquals(src, c.toJson())
    }

    @Test fun lenientShapes() {
        // Top-level list = views; a single view with cards; HA's .storage wrapper.
        assertEquals(1, Lovelace.fromYaml("- title: A\n  cards: []\n").config.views.size)
        assertEquals(1, Lovelace.fromYaml("cards:\n  - type: tile\n    entity: light.a\n").config.views[0].cards.size)
        val storage = """{"version":1,"key":"lovelace","data":{"config":{"views":[{"title":"S","cards":[]}]}}}"""
        assertEquals("S", Lovelace.fromJsonText(storage).config.views[0].title)
        // Bad cards are skipped with a warning, not fatal.
        val r = Lovelace.fromYaml("views:\n  - cards:\n      - just a string\n      - {entity: light.a}\n      - {type: tile, entity: light.a}\n")
        assertEquals(1, r.config.views[0].cards.size)
        assertEquals(2, r.warnings.size)
    }

    @Test fun invalidDocumentsAreRejected() {
        assertFailsWith<DashboardException> { Lovelace.fromYaml("views: 3\n") }
        assertFailsWith<DashboardException> { Lovelace.fromYaml("views:\n  - cards: {a: 1}\n") }
        assertFailsWith<DashboardException> { Lovelace.fromYaml("views: [\n") }
        assertFailsWith<DashboardException> { Lovelace.parse(JsonPrimitive("x")) }
        val many = JsonObject(mapOf("views" to JsonArray(listOf(JsonObject(mapOf("cards" to JsonArray(List(Lovelace.MAX_CARDS + 1) {
            JsonObject(mapOf("type" to JsonPrimitive("tile"), "entity" to JsonPrimitive("light.a")))
        })))))))
        assertFailsWith<DashboardException> { Lovelace.parse(many) }
    }

    @Test fun entitiesOfCardsIncludeNestedOnes() {
        val c = Lovelace.fromYaml(haYaml).config.views[0].cards
        assertEquals(listOf("light.living_room", "switch.fan"), Lovelace.entitiesOf(c[0]))
        assertEquals(listOf("light.a", "light.b"), Lovelace.entitiesOf(c[17]))
        assertEquals(listOf("camera.porch"), Lovelace.entitiesOf(c[9]))
    }

    @Test fun emptyConfigSerializes() {
        val c = LovelaceConfig()
        val j = c.toJson()
        assertEquals(0, j["views"]!!.jsonArray.size)
        assertNull(j["title"])
        assertEquals(c, Lovelace.parse(j).config)
        assertEquals(JsonArray(emptyList()), LovelaceView(title = "x").toJson()["cards"]!!.jsonArray)
        assertEquals(null, LovelaceView(title = "x", sections = emptyList()).toJson()["cards"])
        assertEquals("x", LovelaceView(title = "x").toJson()["title"]!!.jsonPrimitive.content)
        assertTrue(LovelaceSection(cards = emptyList()).toJson().jsonObject.containsKey("cards"))
    }
}
