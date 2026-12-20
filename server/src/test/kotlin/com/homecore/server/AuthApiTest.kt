package com.homecore.server

import com.homecore.server.api.HomeCoreJson
import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.parameters
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.add
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Onboarding, `/auth/token`, roles, pairing, long-lived tokens, integrations admin, history and subscribe_entities. */
class AuthApiTest {

    private fun serverTest(block: suspend ApplicationTestBuilder.(ServerHarness) -> Unit) {
        ServerHarness().use { harness ->
            testApplication {
                application { homecoreModule(harness.ctx) }
                block(harness)
            }
        }
    }

    private fun json(text: String): JsonObject = HomeCoreJson.parseToJsonElement(text).jsonObject
    private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private suspend fun HttpClient.postJson(path: String, body: JsonObject, token: String? = null): HttpResponse = post(path) {
        token?.let { header(HttpHeaders.Authorization, "Bearer $it") }
        contentType(ContentType.Application.Json)
        setBody(HomeCoreJson.encodeToString(JsonElement.serializer(), body))
    }

    private suspend fun HttpClient.onboard(username: String = "alice", password: String = "correct horse"): HttpResponse =
        postJson("/api/onboarding/users", buildJsonObject {
            put("name", "Alice")
            put("username", username)
            put("password", password)
            put("client_id", "http://app/")
            put("setup_code", TEST_SETUP_CODE)
        })

    private suspend fun HttpClient.token(vararg fields: Pair<String, String>): HttpResponse =
        submitForm("/auth/token", parameters { fields.forEach { (k, v) -> append(k, v) } })

    private suspend fun HttpClient.passwordLogin(username: String, password: String): JsonObject {
        val response = token("grant_type" to "password", "username" to username, "password" to password, "client_id" to "http://app/")
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        return json(response.bodyAsText())
    }

    // ------------------------------------------------------------------ WebSocket helpers

    private suspend fun DefaultClientWebSocketSession.receiveJson(): JsonObject =
        json(withTimeout(5_000) { (incoming.receive() as Frame.Text).readText() })

    private suspend fun DefaultClientWebSocketSession.sendJson(message: JsonObject) =
        send(Frame.Text(HomeCoreJson.encodeToString(JsonElement.serializer(), message)))

    private suspend fun DefaultClientWebSocketSession.auth(token: String) {
        assertEquals("auth_required", receiveJson().str("type"))
        sendJson(buildJsonObject { put("type", "auth"); put("access_token", token) })
        assertEquals("auth_ok", receiveJson().str("type"))
    }

    private suspend fun DefaultClientWebSocketSession.call(id: Long, type: String, block: JsonObjectBuilder.() -> Unit = {}): JsonObject {
        sendJson(buildJsonObject { put("id", id); put("type", type); block() })
        repeat(50) {
            val m = receiveJson()
            if (m.str("type") == "result" && m["id"]?.jsonPrimitive?.content == id.toString()) return m
        }
        error("no result for $id")
    }

    private fun JsonObject.success() = this["success"]?.jsonPrimitive?.content == "true"
    private fun JsonObject.errorCode() = this["error"]?.jsonObject?.str("code")

    // ------------------------------------------------------------------ onboarding and tokens

    @Test
    fun onboardingIsAllowedOnlyOnce() = serverTest { _ ->
        assertEquals("false", json("{\"x\":" + client.get("/api/onboarding").bodyAsText() + "}")["x"]!!.jsonArray[0].jsonObject["done"]!!.jsonPrimitive.content)
        val first = client.onboard()
        assertEquals(HttpStatusCode.OK, first.status, first.bodyAsText())
        val code = json(first.bodyAsText()).str("auth_code")
        assertNotNull(code)

        val second = client.onboard(username = "mallory")
        assertEquals(HttpStatusCode.Forbidden, second.status)

        // The onboarding code is exchanged once for tokens.
        val exchanged = client.token("grant_type" to "authorization_code", "code" to code, "client_id" to "http://app/")
        assertEquals(HttpStatusCode.OK, exchanged.status, exchanged.bodyAsText())
        assertNotNull(json(exchanged.bodyAsText()).str("refresh_token"))
        val again = client.token("grant_type" to "authorization_code", "code" to code, "client_id" to "http://app/")
        assertEquals(HttpStatusCode.BadRequest, again.status)
    }

    @Test
    fun passwordGrantAndRefreshGrant() = serverTest { _ ->
        client.onboard()
        val login = client.passwordLogin("Alice", "correct horse") // usernames are case-insensitive
        val access = login.str("access_token")!!
        val refresh = login.str("refresh_token")!!
        assertEquals(1800L, login["expires_in"]!!.jsonPrimitive.content.toLong())
        assertEquals(HttpStatusCode.OK, client.get("/api/states") { header(HttpHeaders.Authorization, "Bearer $access") }.status)

        val refreshed = client.token("grant_type" to "refresh_token", "refresh_token" to refresh, "client_id" to "http://app/")
        assertEquals(HttpStatusCode.OK, refreshed.status)
        val newAccess = json(refreshed.bodyAsText()).str("access_token")!!
        assertNotEquals(access, newAccess)
        assertEquals(HttpStatusCode.OK, client.get("/api/states") { header(HttpHeaders.Authorization, "Bearer $newAccess") }.status)

        // Refresh tokens are not access tokens, and a wrong client id cannot use them.
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/states") { header(HttpHeaders.Authorization, "Bearer $refresh") }.status)
        assertEquals(HttpStatusCode.BadRequest, client.token("grant_type" to "refresh_token", "refresh_token" to refresh, "client_id" to "other").status)

        val wrong = client.token("grant_type" to "password", "username" to "alice", "password" to "wrong password", "client_id" to "x")
        assertEquals(HttpStatusCode.BadRequest, wrong.status)
        assertEquals("invalid_grant", json(wrong.bodyAsText()).str("error"))

        // Revoking the refresh token kills its access tokens.
        client.submitForm("/auth/revoke", parameters { append("token", refresh) })
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/states") { header(HttpHeaders.Authorization, "Bearer $newAccess") }.status)
    }

    @Test
    fun legacyOwnerTokenStillWorksAfterOnboarding() = serverTest { h ->
        client.onboard()
        assertEquals(HttpStatusCode.OK, client.get("/api/states") { header(HttpHeaders.Authorization, "Bearer ${h.owner}") }.status)
        createClient { install(ClientWebSockets) }.webSocket("/api/websocket") {
            auth(h.owner)
            val me = call(1, "auth/current_user")
            assertEquals("owner", me["result"]!!.jsonObject.str("role"))
            assertTrue(call(2, "homecore/users/list").success())
        }
    }

    @Test
    fun loginIsRateLimited() = serverTest { _ ->
        val statuses = (1..12).map { client.token("grant_type" to "password", "username" to "x", "password" to "y").status }
        assertTrue(HttpStatusCode.TooManyRequests in statuses, statuses.toString())
    }

    // ------------------------------------------------------------------ roles

    @Test
    fun nonAdminUsersCannotRunAdminCommands() = serverTest { h ->
        client.onboard()
        val ws = createClient { install(ClientWebSockets) }
        val ownerAccess = client.passwordLogin("alice", "correct horse").str("access_token")!!
        ws.webSocket("/api/websocket") {
            auth(ownerAccess)
            val created = call(1, "homecore/users/create") {
                put("username", "bob"); put("password", "bob password"); put("role", "user")
            }
            assertTrue(created.success(), created.toString())
            assertTrue(call(2, "homecore/integrations/list").success())
        }
        val bobAccess = client.passwordLogin("bob", "bob password").str("access_token")!!
        ws.webSocket("/api/websocket") {
            auth(bobAccess)
            assertEquals("unauthorized", call(1, "homecore/integrations/list").errorCode())
            assertEquals("unauthorized", call(2, "homecore/integrations/upsert") {
                put("config", buildJsonObject { put("kind", "SHELLY"); put("name", "x"); put("host", "10.0.0.9") })
            }.errorCode())
            assertEquals("unauthorized", call(3, "homecore/users/create") {
                put("username", "eve"); put("password", "eve password")
            }.errorCode())
            // Normal commands work.
            assertTrue(call(4, "get_states").success())
            val me = call(5, "auth/current_user")["result"]!!.jsonObject
            assertEquals("user", me.str("role"))
            assertEquals("false", me["is_admin"]!!.jsonPrimitive.content)
        }
        val pairing = client.post("/api/pairing/start") { header(HttpHeaders.Authorization, "Bearer $bobAccess") }
        assertEquals(HttpStatusCode.Forbidden, pairing.status)
        assertTrue(h.hub.integrationConfigs().isEmpty())
    }

    // ------------------------------------------------------------------ long-lived tokens and pairing

    @Test
    fun longLivedTokenFromWebSocket() = serverTest { _ ->
        client.onboard()
        val access = client.passwordLogin("alice", "correct horse").str("access_token")!!
        var llt = ""
        createClient { install(ClientWebSockets) }.webSocket("/api/websocket") {
            auth(access)
            val result = call(1, "auth/long_lived_access_token") { put("client_name", "Wall tablet"); put("lifespan", 365) }
            assertTrue(result.success(), result.toString())
            llt = result["result"]!!.jsonPrimitive.content
            assertEquals("invalid_format", call(2, "auth/long_lived_access_token") { put("client_name", "Wall tablet") }.errorCode())
        }
        assertEquals(HttpStatusCode.OK, client.get("/api/states") { header(HttpHeaders.Authorization, "Bearer $llt") }.status)
    }

    @Test
    fun pairingCodeIsSingleUse() = serverTest { h ->
        val start = client.post("/api/pairing/start") { header(HttpHeaders.Authorization, "Bearer ${h.owner}") }
        assertEquals(HttpStatusCode.OK, start.status, start.bodyAsText())
        val offer = json(start.bodyAsText())
        val code = offer.str("code")!!
        val payload = offer.str("payload")!!
        assertTrue(payload.startsWith("homecore://pair?host="), payload)
        assertTrue(payload.contains("port=8123") && payload.contains("code=$code"), payload)

        val claim = client.postJson("/api/pairing/claim", buildJsonObject { put("code", code.lowercase()); put("device_name", "Pixel") })
        assertEquals(HttpStatusCode.OK, claim.status, claim.bodyAsText())
        val token = json(claim.bodyAsText()).str("access_token")!!
        assertEquals(HttpStatusCode.OK, client.get("/api/states") { header(HttpHeaders.Authorization, "Bearer $token") }.status)

        val reuse = client.postJson("/api/pairing/claim", buildJsonObject { put("code", code); put("device_name", "Other") })
        assertEquals(HttpStatusCode.Forbidden, reuse.status)
    }

    @Test
    fun pairingClaimsAreRateLimited() = serverTest { _ ->
        val statuses = (1..7).map {
            client.postJson("/api/pairing/claim", buildJsonObject { put("code", "AAAA-AAA$it"); put("device_name", "x") }).status
        }
        assertEquals(HttpStatusCode.Forbidden, statuses.first())
        assertEquals(HttpStatusCode.TooManyRequests, statuses.last())
    }

    // ------------------------------------------------------------------ integrations admin

    @Test
    fun integrationsAdminCommandsRedactPasswords() = serverTest { h ->
        createClient { install(ClientWebSockets) }.webSocket("/api/websocket") {
            auth(h.owner)
            val saved = call(1, "homecore/integrations/upsert") {
                put("config", buildJsonObject {
                    put("id", "mqtt-main"); put("kind", "MQTT"); put("name", "Broker"); put("host", "10.0.0.5")
                    put("username", "hc"); put("password", "sup3r-secret")
                })
            }
            assertTrue(saved.success(), saved.toString())
            assertFalse(saved.toString().contains("sup3r-secret"))

            val list = call(2, "homecore/integrations/list")["result"]!!.jsonArray
            val entry = list.single().jsonObject
            assertEquals("mqtt-main", entry.str("id"))
            assertEquals("true", entry["has_password"]!!.jsonPrimitive.content)
            assertFalse(list.toString().contains("sup3r-secret"))

            // Update without a password keeps the stored one.
            call(3, "homecore/integrations/upsert") {
                put("config", buildJsonObject { put("id", "mqtt-main"); put("kind", "MQTT"); put("name", "Renamed"); put("host", "10.0.0.5") })
            }
            val stored = h.hub.integrationConfigs().single()
            assertEquals("Renamed", stored.name)
            assertEquals("sup3r-secret", stored.password)

            assertTrue(call(4, "homecore/integrations/remove") { put("entry_id", "mqtt-main") }.success())
            assertEquals("not_found", call(5, "homecore/integrations/remove") { put("entry_id", "mqtt-main") }.errorCode())
            assertTrue(h.hub.integrationConfigs().isEmpty())
        }
    }

    // ------------------------------------------------------------------ history and subscribe_entities

    @Test
    fun historyOverWebSocketAndRest() = serverTest { h ->
        val start = kotlinx.datetime.Clock.System.now() - kotlin.time.Duration.parse("1m")
        h.entities.states.set("switch.fake_plug", "on", buildJsonObject { put("friendly_name", "Fake plug"); put("password", "pw") })
        h.recorder.flush()
        createClient { install(ClientWebSockets) }.webSocket("/api/websocket") {
            auth(h.owner)
            val result = call(1, "history/history_during_period") {
                put("start_time", start.toString())
                putJsonArray("entity_ids") { add("switch.fake_plug") }
            }
            assertTrue(result.success(), result.toString())
            val rows = result["result"]!!.jsonObject["switch.fake_plug"]!!.jsonArray
            assertEquals("on", rows.last().jsonObject.str("s"))
            assertNotNull(rows.last().jsonObject["lu"])
            assertFalse(result.toString().contains("\"pw\""))
        }
        val rest = client.get("/api/history/period/$start?filter_entity_id=switch.fake_plug") {
            header(HttpHeaders.Authorization, "Bearer ${h.owner}")
        }
        assertEquals(HttpStatusCode.OK, rest.status, rest.bodyAsText())
        val lists = HomeCoreJson.parseToJsonElement(rest.bodyAsText()).jsonArray
        val last = lists.single().jsonArray.last().jsonObject
        assertEquals("switch.fake_plug", last.str("entity_id"))
        assertEquals("on", last.str("state"))
        assertFalse("password" in last["attributes"]!!.jsonObject)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/history/period/$start").status)
        assertEquals(HttpStatusCode.BadRequest, client.get("/api/history/period/not-a-date") { header(HttpHeaders.Authorization, "Bearer ${h.owner}") }.status)
    }

    @Test
    fun subscribeEntitiesSendsSnapshotThenDiffs() = serverTest { h ->
        h.entities.states.set("light.desk", "on", buildJsonObject { put("brightness", 100); put("color_mode", "brightness") })
        createClient { install(ClientWebSockets) }.webSocket("/api/websocket") {
            auth(h.owner)
            sendJson(buildJsonObject { put("id", 7); put("type", "subscribe_entities") })
            assertTrue(receiveJson().success())
            val initial = receiveJson()
            assertEquals("event", initial.str("type"))
            val a = initial["event"]!!.jsonObject["a"]!!.jsonObject
            assertEquals("off", a["switch.fake_plug"]!!.jsonObject.str("s"))
            val desk = a["light.desk"]!!.jsonObject
            assertEquals("100", desk["a"]!!.jsonObject["brightness"]!!.jsonPrimitive.content)
            assertNotNull(desk["lc"]); assertNotNull(desk["lu"]); assertNotNull(desk["c"])

            // Attribute changed + one removed.
            h.entities.states.set("light.desk", "on", buildJsonObject { put("brightness", 50) })
            val diff = receiveJson()["event"]!!.jsonObject["c"]!!.jsonObject["light.desk"]!!.jsonObject
            assertEquals("50", diff["+"]!!.jsonObject["a"]!!.jsonObject["brightness"]!!.jsonPrimitive.content)
            assertFalse("s" in diff["+"]!!.jsonObject)
            assertEquals("color_mode", diff["-"]!!.jsonObject["a"]!!.jsonArray.single().jsonPrimitive.content)

            // State change.
            h.entities.states.set("light.desk", "off", buildJsonObject { put("brightness", 50) })
            val stateDiff = receiveJson()["event"]!!.jsonObject["c"]!!.jsonObject["light.desk"]!!.jsonObject["+"]!!.jsonObject
            assertEquals("off", stateDiff.str("s"))
            assertNotNull(stateDiff["lc"])

            // Added and removed entities.
            h.entities.states.set("sensor.new", "1")
            assertEquals("1", receiveJson()["event"]!!.jsonObject["a"]!!.jsonObject["sensor.new"]!!.jsonObject.str("s"))
            h.entities.states.remove("sensor.new")
            assertEquals("sensor.new", receiveJson()["event"]!!.jsonObject["r"]!!.jsonArray.single().jsonPrimitive.content)

            // Filtered subscription only sees its entities.
            sendJson(buildJsonObject { put("id", 8); put("type", "subscribe_entities"); putJsonArray("entity_ids") { add("switch.fake_plug") } })
            var filtered: JsonObject
            do {
                filtered = receiveJson()
            } while (!(filtered.str("type") == "event" && filtered["id"]!!.jsonPrimitive.content == "8"))
            assertEquals(setOf("switch.fake_plug"), filtered["event"]!!.jsonObject["a"]!!.jsonObject.keys)
        }
    }
}
