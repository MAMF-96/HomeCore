package com.homecore.server

import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets

/** The automation engine through the server: WS config CRUD, helpers, traces, admin checks, REST config and webhooks. */
class AutomationApiTest {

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

    private suspend fun ApplicationTestBuilder.ownerToken(): String {
        client.onboard(TEST_SETUP_CODE)
        return client.passwordLogin("alice", "correct horse").str("access_token")!!
    }

    private var nextId = 1L
    private suspend fun DefaultClientWebSocketSession.cmd(type: String, block: JsonObjectBuilder.() -> Unit = {}): JsonObject = ask(nextId++, type, block)

    private suspend fun eventually(what: String, check: () -> Boolean) {
        withTimeout(5_000) { while (!check()) delay(20) }
        assertTrue(check(), what)
    }

    private val goAutomation = buildJsonObject {
        put("alias", "Go → plug")
        putJsonArray("triggers") { add(buildJsonObject { put("trigger", "state"); put("entity_id", "input_boolean.go"); put("to", "on") }) }
        putJsonArray("actions") {
            add(buildJsonObject { put("action", "switch.turn_on"); putJsonObject("target") { put("entity_id", "switch.fake_plug") } })
        }
    }

    @Test
    fun automationFiresThroughFakeIntegrationAndIsTraced() = serverTest { h ->
        val token = ownerToken()
        createClient { install(ClientWebSockets) }.webSocket("/api/websocket") {
            assertTrue(authenticate(token))
            val created = cmd("input_boolean/create") { put("name", "Go") }
            assertTrue(created.success(), created.toString())
            assertEquals("go", created["result"]!!.jsonObject.str("id"))
            assertEquals(1, cmd("input_boolean/list")["result"]!!.jsonArray.size)

            val saved = cmd("config/automation/config/set") { put("automation_id", "go_plug"); put("config", goAutomation) }
            assertTrue(saved.success(), saved.toString())
            assertEquals("automation.go_plug", saved["result"]!!.jsonObject.str("entity_id"))
            val got = cmd("config/automation/config/get") { put("automation_id", "go_plug") }["result"]!!.jsonObject
            assertEquals("Go → plug", got.str("alias"))
            assertEquals("Go → plug", cmd("automation/config") { put("entity_id", "automation.go_plug") }["result"]!!.jsonObject["config"]!!.jsonObject.str("alias"))
            assertTrue(cmd("config/automation/list")["result"]!!.jsonArray.any { it.jsonObject.str("id") == "go_plug" })

            val call = cmd("call_service") { put("domain", "input_boolean"); put("service", "turn_on"); putJsonObject("target") { put("entity_id", "input_boolean.go") } }
            assertTrue(call.success(), call.toString())
            eventually("plug switched on by the automation") { h.entities.states["switch.fake_plug"]?.state == "on" }
            assertEquals(1, h.fakeCalls.size)

            eventually("trace stored") { h.ctx.automation!!.traces.list("automation", "go_plug").any { it.state == "stopped" } }
            val traces = cmd("automation/trace/list") { put("item_id", "go_plug") }["result"]!!.jsonArray
            assertEquals(1, traces.size)
            val runId = traces[0].jsonObject.str("run_id")!!
            val trace = cmd("trace/get") { put("domain", "automation"); put("item_id", "go_plug"); put("run_id", runId) }["result"]!!.jsonObject
            assertEquals("finished", trace.str("script_execution"))
            assertNotNull(trace["trace"]!!.jsonObject["action/0"])

            val invalid = cmd("config/automation/config/set") {
                put("automation_id", "bad"); put("config", buildJsonObject { putJsonArray("triggers") { add(buildJsonObject { put("trigger", "nope") }) } })
            }
            assertEquals("invalid_format", invalid.errorCode())
            assertTrue(cmd("config/automation/config/delete") { put("automation_id", "go_plug") }.success())
            assertEquals("not_found", cmd("config/automation/config/get") { put("automation_id", "go_plug") }.errorCode())
            assertEquals("not_found", cmd("config/automation/config/delete") { put("automation_id", "go_plug") }.errorCode())
        }
    }

    @Test
    fun scriptsScenesBlueprintsHelpersAndTemplates() = serverTest { h ->
        val token = ownerToken()
        createClient { install(ClientWebSockets) }.webSocket("/api/websocket") {
            assertTrue(authenticate(token))
            val script = cmd("config/script/config/set") {
                put("script_id", "plug_on")
                put("config", "alias: Plug on\nsequence:\n  - action: switch.turn_on\n    target: {entity_id: switch.fake_plug}\n")
            }
            assertTrue(script.success(), script.toString())
            assertTrue(cmd("call_service") { put("domain", "script"); put("service", "plug_on") }.success())
            eventually("script ran") { h.entities.states["switch.fake_plug"]?.state == "on" }
            assertEquals("Plug on", cmd("config/script/config/get") { put("script_id", "plug_on") }["result"]!!.jsonObject.str("alias"))

            val captured = cmd("scene/capture") { putJsonArray("entity_ids") { add(kotlinx.serialization.json.JsonPrimitive("switch.fake_plug")) } }["result"]!!.jsonObject
            assertEquals("on", captured["switch.fake_plug"]!!.jsonPrimitive.content)
            assertTrue(cmd("config/scene/config/set") { put("scene_id", "evening"); put("config", buildJsonObject { put("name", "Evening"); put("entities", captured) }) }.success())
            assertTrue(cmd("config/scene/list")["result"]!!.jsonArray.any { it.jsonObject.str("entity_id") == "scene.evening" })

            val bps = cmd("blueprint/list") { put("domain", "automation") }["result"]!!.jsonObject
            assertTrue("homecore/motion_light.yaml" in bps.keys, bps.keys.toString())
            val imported = cmd("blueprint/import") {
                put("path", "me/plug.yaml")
                put("yaml", "blueprint:\n  name: Plug\n  domain: automation\n  input:\n    who: {name: Who}\ntriggers: [{trigger: event, event_type: !input who}]\nactions: [{action: switch.turn_on, target: {entity_id: switch.fake_plug}}]\n")
            }
            assertTrue(imported.success(), imported.toString())
            assertTrue(cmd("config/automation/config/set") {
                put("automation_id", "from_bp")
                put("config", buildJsonObject { putJsonObject("use_blueprint") { put("path", "me/plug.yaml"); putJsonObject("input") { put("who", "doorbell") } } })
            }.success())
            assertEquals("invalid_format", cmd("blueprint/delete") { put("path", "me/plug.yaml") }.errorCode(), "in use")

            val counter = cmd("counter/create") { put("name", "Visits"); put("step", 2) }
            assertTrue(counter.success(), counter.toString())
            assertTrue(cmd("counter/update") { put("counter_id", "visits"); put("step", 3) }.success())
            assertTrue(cmd("call_service") { put("domain", "counter"); put("service", "increment"); putJsonObject("target") { put("entity_id", "counter.visits") } }.success())
            eventually("counter incremented") { h.entities.states["counter.visits"]?.state == "3" }
            assertTrue(cmd("counter/delete") { put("counter_id", "visits") }.success())
            assertEquals("not_found", cmd("counter/delete") { put("counter_id", "visits") }.errorCode())

            val rendered = cmd("render_template") { put("template", "{{ states('switch.fake_plug') }} {{ 2 * 21 }}") }["result"]!!.jsonObject
            assertEquals("on 42", rendered.str("result"))
            assertEquals(listOf("switch.fake_plug"), rendered["listeners"]!!.jsonObject["entities"]!!.jsonArray.map { it.jsonPrimitive.content })
            assertEquals("template_error", cmd("render_template") { put("template", "{{ 1 + }}") }.errorCode())

            val loc = cmd("config/core/update") { put("latitude", 52.37); put("longitude", 4.89); put("time_zone", "Europe/Amsterdam") }
            assertTrue(loc.success(), loc.toString())
            assertEquals("Europe/Amsterdam", cmd("homecore/automation/location")["result"]!!.jsonObject.str("time_zone"))
            assertEquals("invalid_format", cmd("config/core/update") { put("latitude", 123) }.errorCode())
        }
    }

    @Test
    fun integrationActionsAndHomekitAdminCommandsDenyNonAdmins() = serverTest { _ ->
        val token = ownerToken()
        val ws = createClient { install(ClientWebSockets) }
        ws.webSocket("/api/websocket") {
            assertTrue(authenticate(token))
            assertTrue(cmd("homecore/users/create") { put("username", "carol"); put("password", "carol password"); put("role", "user") }.success())
        }
        val carol = client.passwordLogin("carol", "carol password").str("access_token")!!
        ws.webSocket("/api/websocket") {
            assertTrue(authenticate(carol))
            // Inclusion, raw Z-Wave value writes, Matter commissioning and the HomeKit bridge are admin-only.
            for (action in listOf("start_inclusion", "set_value", "refresh_value")) {
                assertEquals("unauthorized", cmd("homecore/integrations/action") { put("entry_id", "zw"); put("action", action); put("params", buildJsonObject { put("node_id", 2) }) }.errorCode(), action)
            }
            assertEquals("unauthorized", cmd("homekit/configure") { put("enabled", true) }.errorCode())
            assertEquals("unauthorized", cmd("homekit/show_setup").errorCode())
            assertEquals("unauthorized", cmd("homekit/reset_pairings").errorCode())
        }
    }

    @Test
    fun writesNeedAdminAndReadsDoNot() = serverTest { _ ->
        val token = ownerToken()
        val ws = createClient { install(ClientWebSockets) }
        ws.webSocket("/api/websocket") {
            assertTrue(authenticate(token))
            assertTrue(cmd("homecore/users/create") { put("username", "bob"); put("password", "bob password"); put("role", "user") }.success())
            assertTrue(cmd("config/automation/config/set") { put("automation_id", "a"); put("config", goAutomation) }.success())
        }
        val bob = client.passwordLogin("bob", "bob password").str("access_token")!!
        ws.webSocket("/api/websocket") {
            assertTrue(authenticate(bob))
            assertEquals("unauthorized", cmd("config/automation/config/set") { put("automation_id", "b"); put("config", goAutomation) }.errorCode())
            assertEquals("unauthorized", cmd("config/automation/config/delete") { put("automation_id", "a") }.errorCode())
            assertEquals("unauthorized", cmd("input_boolean/create") { put("name", "x") }.errorCode())
            // Rendering is open to every user, but rate-limited per connection: a burst is cut short.
            assertTrue(cmd("render_template") { put("template", "{{ 1 }}") }.success())
            val burst = (1..60).map { cmd("render_template") { put("template", "{{ 1 }}") } }
            assertTrue(burst.any { it.errorCode() == "rate_limited" }, "no render was rate-limited")
            assertEquals("unauthorized", cmd("automation/reload").errorCode())
            // Configs and traces show the home's actions and data: admin only, for WS and REST alike.
            assertEquals("unauthorized", cmd("config/automation/config/get") { put("automation_id", "a") }.errorCode())
            assertEquals("unauthorized", cmd("automation/config") { put("entity_id", "automation.a") }.errorCode())
            assertEquals("unauthorized", cmd("trace/list").errorCode())
            assertTrue(cmd("config/automation/list").success())
            assertTrue(cmd("input_boolean/list").success())
        }
        val forbidden = client.postJson("/api/config/automation/config/c", goAutomation, bob)
        assertEquals(HttpStatusCode.Forbidden, forbidden.status)
        val read = client.get("/api/config/automation/config/a") { header(HttpHeaders.Authorization, "Bearer $bob") }
        assertEquals(HttpStatusCode.Forbidden, read.status)
        val adminRead = client.get("/api/config/automation/config/a") { header(HttpHeaders.Authorization, "Bearer $token") }
        assertEquals(HttpStatusCode.OK, adminRead.status)
    }

    @Test
    fun restConfigAndWebhooks() = serverTest { h ->
        val token = ownerToken()
        val hooked = buildJsonObject {
            putJsonArray("triggers") { add(buildJsonObject { put("trigger", "webhook"); put("webhook_id", "door-hook"); putJsonArray("allowed_methods") { add(kotlinx.serialization.json.JsonPrimitive("POST")) } }) }
            putJsonArray("actions") {
                add(buildJsonObject {
                    put("action", "switch.turn_on"); putJsonObject("target") { put("entity_id", "switch.fake_plug") }
                    putJsonObject("data") { put("who", "{{ trigger.json.who }}") }
                })
            }
        }
        val saved = client.postJson("/api/config/automation/config/hook", hooked, token)
        assertEquals(HttpStatusCode.OK, saved.status, saved.bodyAsText())
        val got = client.get("/api/config/automation/config/hook") { header(HttpHeaders.Authorization, "Bearer $token") }
        assertEquals("webhook", parseJson(got.bodyAsText())["triggers"]!!.jsonArray[0].jsonObject.str("trigger"))
        assertEquals(HttpStatusCode.BadRequest, client.postJson("/api/config/automation/config/bad", buildJsonObject { put("triggers", "x") }, token).status)
        assertEquals(HttpStatusCode.NotFound, client.get("/api/config/automation/config/none") { header(HttpHeaders.Authorization, "Bearer $token") }.status)

        // Unknown ids answer 200 too (no probing).
        assertEquals(HttpStatusCode.OK, client.postJson("/api/webhook/unknown", buildJsonObject { }).status)
        // Test clients are loopback, a trusted proxy: a local_only hook fires only for a forwarded LAN client. Without the
        // header, or with a public client address, the request is not local and the hook does not run.
        val before = h.fakeCalls.size
        assertEquals(HttpStatusCode.OK, client.postJson("/api/webhook/door-hook", buildJsonObject { put("who", "direct") }).status)
        assertEquals(HttpStatusCode.OK, client.postJson("/api/webhook/door-hook", buildJsonObject { put("who", "public") }, configure = { header("X-Forwarded-For", "203.0.113.9") }).status)
        delay(200)
        assertEquals(before, h.fakeCalls.size)
        assertEquals(HttpStatusCode.OK, client.postJson("/api/webhook/door-hook", buildJsonObject { put("who", "postman") }, configure = { header("X-Forwarded-For", "192.168.1.20") }).status)
        eventually("webhook automation ran") { h.fakeCalls.isNotEmpty() }
        assertEquals("postman", h.fakeCalls.single().data.str("who"))

        assertEquals(HttpStatusCode.OK, client.delete("/api/config/automation/config/hook") { header(HttpHeaders.Authorization, "Bearer $token") }.status)
        assertTrue(h.ctx.automation!!.automations.config("hook") == null)
    }
}
