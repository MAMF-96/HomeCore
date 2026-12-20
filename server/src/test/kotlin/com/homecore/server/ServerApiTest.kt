package com.homecore.server

import com.homecore.server.api.HomeCoreJson
import io.ktor.client.call.body
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ServerApiTest {

    // ------------------------------------------------------------------ helpers

    private fun serverTest(block: suspend ApplicationTestBuilder.(ServerHarness) -> Unit) {
        ServerHarness().use { harness ->
            testApplication {
                application { homecoreModule(harness.ctx) }
                block(harness)
            }
        }
    }

    private fun ApplicationTestBuilder.wsClient() = createClient { install(ClientWebSockets) }

    private suspend fun DefaultClientWebSocketSession.receiveJson(): JsonObject =
        HomeCoreJson.parseToJsonElement(receiveText()).jsonObject

    private suspend fun DefaultClientWebSocketSession.receiveText(): String =
        withTimeout(5_000) { (incoming.receive() as Frame.Text).readText() }

    private suspend fun DefaultClientWebSocketSession.sendJson(message: JsonObject) {
        send(Frame.Text(HomeCoreJson.encodeToString(JsonElement.serializer(), message)))
    }

    /** Receives until a message satisfies [predicate]; events may arrive before the result they accompany. */
    private suspend fun DefaultClientWebSocketSession.receiveUntil(predicate: (JsonObject) -> Boolean): JsonObject {
        repeat(50) {
            val message = receiveJson()
            if (predicate(message)) return message
        }
        error("expected message not received")
    }

    private suspend fun DefaultClientWebSocketSession.authenticate(token: String): JsonObject {
        assertEquals("auth_required", receiveJson().str("type"))
        sendJson(buildJsonObject { put("type", "auth"); put("access_token", token) })
        return receiveJson()
    }

    private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun command(id: Long, type: String, block: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit = {}): JsonObject =
        buildJsonObject {
            put("id", id)
            put("type", type)
            block()
        }

    private fun seedCamera(harness: ServerHarness) {
        harness.entities.states.set("camera.garage", "streaming", buildJsonObject {
            put("friendly_name", "Garage")
            put("stream_url", "rtsp://admin:hunter2@192.168.1.20:554/live")
            put("password", "hunter2")
            put("token", "t0k3n-value")
            put("nested", buildJsonObject { put("secret", "s3cret-value") })
        })
    }

    // ------------------------------------------------------------------ WebSocket

    @Test
    fun websocketAuthSucceedsAndAnswersPing() = serverTest { h ->
        val ws = wsClient()
        ws.webSocket("/api/websocket") {
            val result = authenticate(h.owner)
            assertEquals("auth_ok", result.str("type"))
            sendJson(command(1, "ping"))
            val pong = receiveJson()
            assertEquals("pong", pong.str("type"))
            assertEquals(1L, pong["id"]?.jsonPrimitive?.content?.toLong())
        }
    }

    @Test
    fun websocketRejectsWrongTokenAndCloses() = serverTest { _ ->
        val ws = wsClient()
        ws.webSocket("/api/websocket") {
            val result = authenticate("not-a-token")
            assertEquals("auth_invalid", result.str("type"))
            val reason = withTimeout(5_000) { closeReason.await() }
            assertNotNull(reason, "server should close after auth_invalid")
        }
    }

    @Test
    fun websocketRequiresAuthMessageFirst() = serverTest { h ->
        val ws = wsClient()
        ws.webSocket("/api/websocket") {
            receiveJson() // auth_required
            sendJson(command(1, "get_states"))
            assertEquals("auth_invalid", receiveJson().str("type"))
        }
    }

    @Test
    fun subscriptionsAreCappedPerConnection() = serverTest { h ->
        val ws = wsClient()
        ws.webSocket("/api/websocket") {
            assertEquals("auth_ok", authenticate(h.owner).str("type"))
            for (i in 1L..100L) {
                sendJson(command(i, "subscribe_events") { put("event_type", "nothing") })
                assertEquals(true, receiveUntil { it.str("type") == "result" }["success"]?.jsonPrimitive?.content == "true")
            }
            sendJson(command(101, "subscribe_events") { put("event_type", "nothing") })
            val rejected = receiveUntil { it.str("type") == "result" }
            assertEquals("too_many_subscriptions", rejected["error"]!!.jsonObject.str("code"))
            // Replacing an existing subscription id is still allowed.
            sendJson(command(5, "subscribe_events") { put("event_type", "nothing") })
            assertEquals("true", receiveUntil { it.str("type") == "result" }["success"]!!.jsonPrimitive.content)
        }
    }

    @Test
    fun oversizedFirstFrameIsRejected() = serverTest { _ ->
        val ws = wsClient()
        ws.webSocket("/api/websocket") {
            receiveJson() // auth_required
            send(Frame.Text("x".repeat(20 * 1024)))
            assertEquals("auth_invalid", receiveJson().str("type"))
        }
    }

    @Test
    fun invalidFormatDoesNotKillSession() = serverTest { h ->
        val ws = wsClient()
        ws.webSocket("/api/websocket") {
            assertEquals("auth_ok", authenticate(h.owner).str("type"))
            send(Frame.Text("not json"))
            assertEquals("invalid_format", receiveJson()["error"]!!.jsonObject.str("code"))
            sendJson(command(1, "ping"))
            assertEquals("pong", receiveJson().str("type"))
        }
    }

    @Test
    fun getStatesReturnsRedactedStates() = serverTest { h ->
        seedCamera(h)
        val ws = wsClient()
        ws.webSocket("/api/websocket") {
            assertEquals("auth_ok", authenticate(h.owner).str("type"))
            sendJson(command(2, "get_states"))
            val result = receiveJson()
            assertEquals(true, result["success"]?.jsonPrimitive?.content?.toBoolean())
            val states = result["result"]!!.jsonArray
            val camera = states.map { it.jsonObject }.first { it.str("entity_id") == "camera.garage" }
            val attributes = camera["attributes"]!!.jsonObject
            assertEquals("rtsp://192.168.1.20:554/live", attributes.str("stream_url"))
            assertFalse("password" in attributes)
            assertFalse("token" in attributes)
            assertFalse("secret" in attributes["nested"]!!.jsonObject)
            val raw = result.toString()
            assertFalse(raw.contains("hunter2"))
            assertFalse(raw.contains("s3cret-value"))
            assertFalse(raw.contains("t0k3n-value"))
        }
    }

    @Test
    fun callServiceRoutesToFakeIntegration() = serverTest { h ->
        val ws = wsClient()
        ws.webSocket("/api/websocket") {
            assertEquals("auth_ok", authenticate(h.owner).str("type"))
            sendJson(command(3, "call_service") {
                put("domain", "switch")
                put("service", "turn_on")
                put("target", buildJsonObject { put("entity_id", "switch.fake_plug") })
            })
            val result = receiveJson()
            assertEquals(true, result["success"]?.jsonPrimitive?.content?.toBoolean(), result.toString())
            assertNotNull(result["result"]?.jsonObject?.get("context"))
        }
        assertEquals(1, h.fakeCalls.size)
        assertEquals(listOf("switch.fake_plug"), h.fakeCalls.single().entityIds)
        assertEquals("on", h.entities.states.get("switch.fake_plug")?.state)
    }

    @Test
    fun callServiceUnknownServiceReturnsNotFound() = serverTest { h ->
        val ws = wsClient()
        ws.webSocket("/api/websocket") {
            authenticate(h.owner)
            sendJson(command(4, "call_service") { put("domain", "lock"); put("service", "unlock") })
            val result = receiveJson()
            assertEquals(false, result["success"]?.jsonPrimitive?.content?.toBoolean())
            assertEquals("not_found", result["error"]!!.jsonObject.str("code"))
        }
    }

    @Test
    fun subscribeEventsStreamsStateChanges() = serverTest { h ->
        val ws = wsClient()
        ws.webSocket("/api/websocket") {
            authenticate(h.owner)
            sendJson(command(5, "subscribe_events") { put("event_type", "state_changed") })
            assertEquals(true, receiveJson()["success"]?.jsonPrimitive?.content?.toBoolean())

            sendJson(command(6, "call_service") {
                put("domain", "switch")
                put("service", "turn_on")
                put("target", buildJsonObject { put("entity_id", "switch.fake_plug") })
            })
            val event = receiveUntil { it.str("type") == "event" }
            assertEquals(5L, event["id"]?.jsonPrimitive?.content?.toLong())
            val data = event["event"]!!.jsonObject["data"]!!.jsonObject
            assertEquals("switch.fake_plug", data.str("entity_id"))
            assertEquals("on", data["new_state"]!!.jsonObject.str("state"))

            sendJson(command(7, "unsubscribe_events") { put("subscription", 5) })
            val unsubscribed = receiveUntil { it["id"]?.jsonPrimitive?.content == "7" }
            assertEquals(true, unsubscribed["success"]?.jsonPrimitive?.content?.toBoolean())
        }
    }

    @Test
    fun getServicesListsRegisteredServices() = serverTest { h ->
        val ws = wsClient()
        ws.webSocket("/api/websocket") {
            authenticate(h.owner)
            sendJson(command(8, "get_services"))
            val services = receiveJson()["result"]!!.jsonObject
            assertTrue(services["switch"]!!.jsonObject.containsKey("turn_on"))
        }
    }

    @Test
    fun getConfigAndUnknownCommand() = serverTest { h ->
        val ws = wsClient()
        ws.webSocket("/api/websocket") {
            authenticate(h.owner)
            sendJson(command(9, "get_config"))
            assertEquals("0.1.0", receiveJson()["result"]!!.jsonObject.str("version"))
            sendJson(command(10, "bogus_command"))
            assertEquals("unknown_command", receiveJson()["error"]!!.jsonObject.str("code"))
        }
    }

    // ------------------------------------------------------------------ REST

    @Test
    fun healthzNeedsNoAuth() = serverTest { _ ->
        val response = client.get("/healthz")
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("ok", HomeCoreJson.parseToJsonElement(response.bodyAsText()).jsonObject.str("status"))
    }

    @Test
    fun restRequiresBearerToken() = serverTest { h ->
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/states").status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/") { header(HttpHeaders.Authorization, "Bearer wrong") }.status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/config") { header(HttpHeaders.Authorization, "Basic abc") }.status)
        val ok = client.get("/api/") { header(HttpHeaders.Authorization, "Bearer ${h.owner}") }
        assertEquals(HttpStatusCode.OK, ok.status)
        assertEquals("API running.", HomeCoreJson.parseToJsonElement(ok.bodyAsText()).jsonObject.str("message"))
    }

    @Test
    fun restStatesAreRedacted() = serverTest { h ->
        seedCamera(h)
        val response = client.get("/api/states") { header(HttpHeaders.Authorization, "Bearer ${h.owner}") }
        assertEquals(HttpStatusCode.OK, response.status)
        val body = response.bodyAsText()
        assertTrue(body.contains("rtsp://192.168.1.20:554/live"))
        assertFalse(body.contains("hunter2"))
        assertFalse(body.contains("admin:"))
        assertFalse(body.contains("t0k3n-value"))
        assertFalse(body.contains("s3cret-value"))
    }

    @Test
    fun restSingleStateAndNotFound() = serverTest { h ->
        val auth = "Bearer ${h.owner}"
        val found = client.get("/api/states/switch.fake_plug") { header(HttpHeaders.Authorization, auth) }
        assertEquals(HttpStatusCode.OK, found.status)
        assertEquals("off", HomeCoreJson.parseToJsonElement(found.bodyAsText()).jsonObject.str("state"))
        val missing = client.get("/api/states/switch.nope") { header(HttpHeaders.Authorization, auth) }
        assertEquals(HttpStatusCode.NotFound, missing.status)
    }

    @Test
    fun restServiceCallRoutesToFakeIntegration() = serverTest { h ->
        val auth = "Bearer ${h.owner}"
        assertEquals(
            HttpStatusCode.Unauthorized,
            client.post("/api/services/switch/turn_on") { contentType(ContentType.Application.Json); setBody("{}") }.status,
        )
        val response = client.post("/api/services/switch/turn_on") {
            header(HttpHeaders.Authorization, auth)
            contentType(ContentType.Application.Json)
            setBody("""{"entity_id":"switch.fake_plug"}""")
        }
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        val changed = HomeCoreJson.parseToJsonElement(response.bodyAsText()).jsonArray
        assertEquals("on", changed.single().jsonObject.str("state"))
        assertEquals(1, h.fakeCalls.size)

        val unknown = client.post("/api/services/lock/unlock") {
            header(HttpHeaders.Authorization, auth)
            contentType(ContentType.Application.Json)
            setBody("{}")
        }
        assertEquals(HttpStatusCode.NotFound, unknown.status)
    }

    @Test
    fun restConfigNeedsAuthAndReportsVersion() = serverTest { h ->
        val response = client.get("/api/config") { header(HttpHeaders.Authorization, "Bearer ${h.owner}") }
        assertEquals("0.1.0", HomeCoreJson.parseToJsonElement(response.bodyAsText()).jsonObject.str("version"))
    }

    @Test
    fun websocketPathIsNotBehindBearerAuth() = serverTest { h ->
        // The WebSocket authenticates with its own message, so the REST guard must not intercept /api/websocket.
        val ws = wsClient()
        ws.webSocket("/api/websocket") {
            assertEquals("auth_required", receiveJson().str("type"))
        }
    }
}
