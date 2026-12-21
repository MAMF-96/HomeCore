package com.homecore.server

import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets

/** Dashboards over the WebSocket API (`lovelace/...`), admin gating, personal dashboards, and the Developer Tools commands. */
class LovelaceApiTest {
    private fun serverTest(block: suspend ApplicationTestBuilder.(ServerHarness) -> Unit) {
        ServerHarness().use { harness ->
            testApplication {
                application { homecoreModule(harness.ctx) }
                startApplication()
                harness.hub.connect()
                block(harness)
                harness.hub.disconnect()
            }
        }
    }

    private var nextId = 1L
    private var bobPath = ""
    private var bobId = ""
    private suspend fun DefaultClientWebSocketSession.cmd(type: String, block: JsonObjectBuilder.() -> Unit = {}): JsonObject = ask(nextId++, type, block)

    private val kitchenConfig = buildJsonObject {
        put("title", "Kitchen")
        putJsonArray("views") {
            add(buildJsonObject {
                put("title", "Main"); put("path", "main")
                putJsonArray("cards") { add(buildJsonObject { put("type", "tile"); put("entity", "switch.fake_plug") }) }
            })
        }
    }

    @Test
    fun dashboardsCrudAndAdminGating() = serverTest { h ->
        client.onboard(TEST_SETUP_CODE)
        val owner = client.passwordLogin("alice", "correct horse").str("access_token")!!
        val ws = createClient { install(ClientWebSockets) }
        ws.webSocket("/api/websocket") {
            assertTrue(authenticate(owner))
            // Nothing saved yet: HA's error code.
            assertEquals("config_not_found", cmd("lovelace/config").errorCode())
            assertEquals(0, cmd("lovelace/dashboards/list")["result"]!!.jsonArray.size)

            val created = cmd("lovelace/dashboards/create") { put("url_path", "dash-kitchen"); put("title", "Kitchen"); put("icon", "mdi:silverware") }
            assertTrue(created.success(), created.toString())
            assertEquals("dash_kitchen", created["result"]!!.jsonObject.str("id"))
            assertEquals("invalid_format", cmd("lovelace/dashboards/create") { put("url_path", "dash-kitchen"); put("title", "Again") }.errorCode())
            assertEquals("invalid_format", cmd("lovelace/dashboards/create") { put("url_path", "nodash"); put("title", "X") }.errorCode())
            assertTrue(cmd("lovelace/dashboards/create") { put("url_path", "dash-admin"); put("title", "Admin"); put("require_admin", true) }.success())

            assertTrue(cmd("lovelace/config/save") { put("url_path", "dash-kitchen"); put("config", kitchenConfig) }.success())
            assertEquals(kitchenConfig, cmd("lovelace/config") { put("url_path", "dash-kitchen") }["result"]!!.jsonObject)
            // YAML text is accepted too (the raw configuration editor).
            val yaml = cmd("lovelace/config/save") { put("config", "title: Home\nviews:\n  - title: Overview\n    cards:\n      - type: markdown\n        content: Hi\n") }
            assertTrue(yaml.success(), yaml.toString())
            assertEquals("Home", cmd("lovelace/config")["result"]!!.jsonObject.str("title"))
            assertEquals("invalid_format", cmd("lovelace/config/save") { put("config", "views: 3\n") }.errorCode())
            assertEquals("invalid_format", cmd("lovelace/config/save") { put("config", "views: [\n") }.errorCode())
            assertEquals("not_found", cmd("lovelace/config/save") { put("url_path", "dash-missing"); put("config", kitchenConfig) }.errorCode())

            val upd = cmd("lovelace/dashboards/update") { put("dashboard_id", "dash_kitchen"); put("title", "Cooking"); put("show_in_sidebar", false) }
            assertEquals("Cooking", upd["result"]!!.jsonObject.str("title"))
            assertEquals(2, cmd("lovelace/dashboards/list")["result"]!!.jsonArray.size)

            assertTrue(cmd("homecore/users/create") { put("username", "bob"); put("password", "bob password"); put("role", "user") }.success())
        }
        assertEquals("Cooking", h.ctx.dashboards!!.get("dash-kitchen")!!.title)

        val bob = client.passwordLogin("bob", "bob password").str("access_token")!!
        ws.webSocket("/api/websocket") {
            assertTrue(authenticate(bob))
            // Reads work for every user; the admin-only dashboard is hidden.
            val list = cmd("lovelace/dashboards/list")["result"]!!.jsonArray.map { it.jsonObject.str("url_path") }
            assertEquals(listOf("dash-kitchen"), list)
            assertEquals("Kitchen", cmd("lovelace/config") { put("url_path", "dash-kitchen") }["result"]!!.jsonObject.str("title"))
            assertEquals("config_not_found", cmd("lovelace/config") { put("url_path", "dash-admin") }.errorCode())
            // Writes to shared dashboards need an admin.
            assertEquals("unauthorized", cmd("lovelace/config/save") { put("url_path", "dash-kitchen"); put("config", kitchenConfig) }.errorCode())
            assertEquals("unauthorized", cmd("lovelace/config/save") { put("config", kitchenConfig) }.errorCode())
            // Non-admins subscribe to state and automation events only.
            assertTrue(cmd("subscribe_events") { put("event_type", "state_changed") }.success())
            assertEquals("unauthorized", cmd("subscribe_events") { put("event_type", "call_service") }.errorCode())
            assertEquals("unauthorized", cmd("lovelace/config/delete").errorCode())
            assertEquals("unauthorized", cmd("lovelace/dashboards/create") { put("url_path", "dash-bob"); put("title", "Bob") }.errorCode())
            assertEquals("unauthorized", cmd("lovelace/dashboards/update") { put("dashboard_id", "dash_kitchen"); put("title", "Mine") }.errorCode())
            assertEquals("unauthorized", cmd("lovelace/dashboards/delete") { put("dashboard_id", "dash_kitchen") }.errorCode())
            assertEquals("not_found", cmd("lovelace/dashboards/delete") { put("dashboard_id", "dash_admin") }.errorCode())
            assertEquals("unauthorized", cmd("fire_event") { put("event_type", "x") }.errorCode())
            assertEquals("unauthorized", cmd("homecore/states/set") { put("entity_id", "switch.fake_plug"); put("state", "on") }.errorCode())

            // A personal dashboard belongs to bob, who may write it.
            val mine = cmd("lovelace/dashboards/create") { put("url_path", "bob-home"); put("title", "Bob"); put("personal", true); put("require_admin", true) }
            assertTrue(mine.success(), mine.toString())
            assertEquals(false, (mine["result"]!!.jsonObject["require_admin"] as JsonPrimitive).content.toBoolean())
            // Personal dashboards are stored under a unique path: the one the server returned is the one to use.
            bobPath = mine["result"]!!.jsonObject.str("url_path")!!
            bobId = mine["result"]!!.jsonObject.str("id")!!
            assertTrue(bobPath.startsWith("bob-home-"), bobPath)
            assertTrue(cmd("lovelace/config/save") { put("url_path", bobPath); put("config", kitchenConfig) }.success())
            assertTrue(cmd("lovelace/dashboards/update") { put("dashboard_id", bobId); put("title", "Bob's") }.success())
            // The size is checked before the config is parsed.
            assertEquals("invalid_format", cmd("lovelace/config/save") { put("url_path", bobPath); put("config", JsonPrimitive("x".repeat(1_000_001))) }.errorCode())
            // Cards nested past the depth limit are refused, not parsed to the bottom.
            val deep = (1..20).fold(buildJsonObject { put("type", "tile") }) { inner, _ ->
                buildJsonObject { put("type", "vertical-stack"); putJsonArray("cards") { add(inner) } }
            }
            val tooDeep = buildJsonObject { putJsonArray("views") { add(buildJsonObject { putJsonArray("cards") { add(deep) } }) } }
            assertEquals("invalid_format", cmd("lovelace/config/save") { put("url_path", bobPath); put("config", tooDeep) }.errorCode())
        }
        assertEquals(h.ctx.dashboards!!.get(bobPath)!!.userId != null, true)

        ws.webSocket("/api/websocket") {
            assertTrue(authenticate(owner))
            // The owner does not see bob's personal dashboard, and cannot write it.
            assertTrue(cmd("lovelace/dashboards/list")["result"]!!.jsonArray.none { it.jsonObject.str("url_path") == bobPath })
            assertEquals("not_found", cmd("lovelace/config/save") { put("url_path", bobPath); put("config", kitchenConfig) }.errorCode())
            assertTrue(cmd("lovelace/dashboards/delete") { put("dashboard_id", "dash_kitchen") }.success())
            assertEquals("config_not_found", cmd("lovelace/config") { put("url_path", "dash-kitchen") }.errorCode())
            assertTrue(cmd("lovelace/config/delete").success())
            assertEquals("config_not_found", cmd("lovelace/config").errorCode())
        }
    }

    @Test
    fun developerToolsCommands() = serverTest { h ->
        client.onboard(TEST_SETUP_CODE)
        val owner = client.passwordLogin("alice", "correct horse").str("access_token")!!
        createClient { install(ClientWebSockets) }.webSocket("/api/websocket") {
            assertTrue(authenticate(owner))
            val set = cmd("homecore/states/set") { put("entity_id", "sensor.dev_test"); put("state", "42"); putJsonObject("attributes") { put("unit_of_measurement", "W") } }
            assertTrue(set.success(), set.toString())
            assertEquals("42", h.entities.states["sensor.dev_test"]!!.state)
            assertEquals("invalid_format", cmd("homecore/states/set") { put("entity_id", "Bad Id"); put("state", "1") }.errorCode())

            val seen = async { withTimeout(5_000) { h.entities.bus.subscribe("dev_tools_test").first() } }
            delay(50)
            val fired = cmd("fire_event") { put("event_type", "dev_tools_test"); putJsonObject("event_data") { put("n", 1) } }
            assertTrue(fired.success(), fired.toString())
            assertEquals("1", (seen.await().data["n"] as JsonPrimitive).content)
            assertEquals("invalid_format", cmd("fire_event") { put("event_type", "bad type!") }.errorCode())
        }
    }
}
