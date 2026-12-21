package com.homecore.server

import com.homecore.smarthome.system.IdentityProof
import com.homecore.smarthome.system.ServerIdentity
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.statement.bodyAsText
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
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
import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets

/** H1 over HTTP, and the location-privacy (H3) and notify (L3, M1) rules over the WebSocket. */
class SecurityApiTest {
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
    private suspend fun DefaultClientWebSocketSession.cmd(type: String, block: JsonObjectBuilder.() -> Unit = {}): JsonObject = ask(nextId++, type, block)
    private fun JsonObject.result() = this["result"]!!

    private suspend fun ApplicationTestBuilder.withUsers(block: suspend (owner: DefaultClientWebSocketSession, bob: suspend (suspend DefaultClientWebSocketSession.() -> Unit) -> Unit) -> Unit) {
        client.onboard(TEST_SETUP_CODE)
        val ownerToken = client.passwordLogin("alice", "correct horse").str("access_token")!!
        val ws = createClient { install(ClientWebSockets) }
        ws.webSocket("/api/websocket") {
            assertTrue(authenticate(ownerToken))
            assertTrue(cmd("homecore/users/create") { put("username", "bob"); put("password", "bob password"); put("role", "user") }.success())
            val bobToken = client.passwordLogin("bob", "bob password").str("access_token")!!
            block(this) { run -> ws.webSocket("/api/websocket") { assertTrue(authenticate(bobToken)); run() } }
        }
    }

    // ------------------------------------------------------------------ H1

    @Test
    fun identityChallengeProvesTheServerToAnEnrolledApp() = serverTest { h ->
        assertEquals(401, client.postJson("/api/identity/enroll", JsonObject(emptyMap())).status.value, "enrolling needs a token")
        client.onboard(TEST_SETUP_CODE)
        val token = client.passwordLogin("alice", "correct horse").str("access_token")!!
        val enrolled = parseJson(client.postJson("/api/identity/enroll", JsonObject(emptyMap()), token).bodyAsText())
        val id = ServerIdentity(enrolled.str("instance_id")!!, enrolled.str("key_id")!!, enrolled.str("secret")!!)
        assertEquals(h.ctx.identity.instanceId, id.instanceId)

        suspend fun challenge(keyId: String, nonce: String) = client.postJson("/api/identity/challenge", buildJsonObject { put("nonce", nonce); put("key_id", keyId) })
        val nonce = IdentityProof.newNonce()
        val answer = parseJson(challenge(id.keyId, nonce).bodyAsText())
        assertTrue(IdentityProof.verify(id, nonce, answer.str("instance_id"), answer.str("signature")))
        // A different nonce needs a different answer (no replay), and another key id yields another signature.
        assertFalse(IdentityProof.verify(id, IdentityProof.newNonce(), answer.str("instance_id"), answer.str("signature")))
        val otherKey = parseJson(challenge("0".repeat(32), nonce).bodyAsText())
        assertFalse(IdentityProof.verify(id, nonce, otherKey.str("instance_id"), otherKey.str("signature")))
        // Malformed input is refused, and no token is needed or involved.
        assertEquals(400, challenge("short", nonce).status.value)
        assertEquals(400, challenge(id.keyId, "x").status.value)
        // Another server instance cannot produce the signature.
        val elsewhere = com.homecore.server.auth.ServerIdentity.ephemeral()
        assertFalse(IdentityProof.verify(id, nonce, elsewhere.instanceId, elsewhere.respond(id.keyId, nonce)))
    }

    @Test
    fun pairingClaimDeliversTheIdentity() = serverTest { h ->
        client.onboard(TEST_SETUP_CODE)
        val token = client.passwordLogin("alice", "correct horse").str("access_token")!!
        val start = parseJson(client.postJson("/api/pairing/start", JsonObject(emptyMap()), token).bodyAsText())
        val claim = parseJson(client.postJson("/api/pairing/claim", buildJsonObject { put("code", start.str("code")!!); put("device_name", "Test phone") }).bodyAsText())
        val id = ServerIdentity(claim.str("instance_id")!!, claim.str("identity_key_id")!!, claim.str("identity_secret")!!)
        val nonce = IdentityProof.newNonce()
        val answer = parseJson(client.postJson("/api/identity/challenge", buildJsonObject { put("nonce", nonce); put("key_id", id.keyId) }).bodyAsText())
        assertTrue(IdentityProof.verify(id, nonce, answer.str("instance_id"), answer.str("signature")))
        assertEquals(h.ctx.identity.instanceId, id.instanceId)
    }

    // ------------------------------------------------------------------ H3

    private fun states(r: JsonObject) = r.result().jsonArray.map { it.jsonObject }
    private fun JsonObject.attrs() = this["attributes"]!!.jsonObject

    @Test
    fun otherPeoplesLocationIsHiddenInTemplatesZonesEventsScenesAndTimes() = serverTest { h ->
        withUsers { owner, bob ->
            val me = owner.cmd("auth/current_user").result().jsonObject.str("id")!!
            val device = owner.cmd("homecore/mobile/register") { put("device_id", "dev-alice-1"); put("device_name", "Alice phone") }
            val tracker = device.result().jsonObject.str("tracker")!!
            assertTrue(owner.cmd("homecore/zones/create") { put("name", "Work"); put("latitude", 10.5); put("longitude", 10.5); put("radius", 500) }.success())
            assertTrue(owner.cmd("homecore/persons/create") { put("name", "Alice"); put("user_id", me); put("device_trackers", JsonArray(listOf(JsonPrimitive(tracker)))) }.success())
            assertTrue(owner.cmd("homecore/mobile/update_location") { put("device_id", "dev-alice-1"); put("latitude", 10.5); put("longitude", 10.5); put("accuracy", 5) }.success())
            kotlinx.coroutines.delay(300)

            val adminZone = states(owner.cmd("get_states")).first { it.str("entity_id") == "zone.work" }
            assertEquals("1", adminZone.str("state"))
            assertNotNull(adminZone.attrs()["persons"])
            assertEquals("Work", states(owner.cmd("get_states")).first { it.str("entity_id") == "person.alice" }.str("state"))

            bob {
                // (a) templates see what Bob sees: no coordinates, no zone name.
                val tpl = """{{ state_attr('person.alice','latitude') }}|{{ state_attr('$tracker','longitude') }}|{{ states('person.alice') }}|{{ states('zone.work') }}|{{ state_attr('zone.work','persons') }}"""
                val rendered = cmd("render_template") { put("template", tpl) }
                assertTrue(rendered.success(), rendered.toString())
                assertEquals("None|None|not_home|0|None", rendered.result().jsonObject.str("result"))
                val adminRendered = owner.cmd("render_template") { put("template", tpl) }
                assertTrue(adminRendered.result().jsonObject.str("result")!!.startsWith("10.5|10.5|Work|1|"), adminRendered.toString())

                // (b) the zone has no persons list and counts only the persons Bob may see.
                val zone = states(cmd("get_states")).first { it.str("entity_id") == "zone.work" }
                assertNull(zone.attrs()["persons"])
                assertEquals("0", zone.str("state"))
                // (e) hidden persons and trackers carry hour-rounded times.
                for (id in listOf("person.alice", tracker)) {
                    val s = states(cmd("get_states")).first { it.str("entity_id") == id }
                    assertTrue(Regex("T\\d\\d:00:00").containsMatchIn(s.str("last_changed")!!), "$id ${s.str("last_changed")}")
                    assertTrue(Regex("T\\d\\d:00:00").containsMatchIn(s.str("last_updated")!!), "$id ${s.str("last_updated")}")
                }
                // (d) a scene cannot capture the hidden entities, but can capture others.
                h.entities.states.set("light.lamp", "on")
                val captured = cmd("scene/capture") { put("entity_ids", JsonArray(listOf("person.alice", tracker, "zone.work", "light.lamp").map(::JsonPrimitive))) }
                assertTrue(captured.success(), captured.toString())
                assertEquals(setOf("light.lamp"), captured.result().jsonObject.keys)
                assertEquals(setOf("light.lamp", "person.alice", tracker, "zone.work").size, owner.cmd("scene/capture") { put("entity_ids", JsonArray(listOf("person.alice", tracker, "zone.work", "light.lamp").map(::JsonPrimitive))) }.result().jsonObject.keys.size)

                // (c) automation_triggered: the source is dropped when it names an entity Bob cannot see.
                assertTrue(cmd("subscribe_events") { put("event_type", "automation_triggered") }.success())
                h.entities.bus.fire("automation_triggered", buildJsonObject { put("name", "Arrive"); put("entity_id", "automation.arrive"); put("source", "person.alice entered zone.work") })
                h.entities.bus.fire("automation_triggered", buildJsonObject { put("name", "Lamp"); put("entity_id", "automation.lamp"); put("source", "state of light.lamp") })
                val first = receiveEvent("automation_triggered")
                assertEquals(JsonNull, first["data"]!!.jsonObject["source"])
                assertEquals("Arrive", first["data"]!!.jsonObject.str("name"))
                assertEquals("state of light.lamp", receiveEvent("automation_triggered")["data"]!!.jsonObject.str("source"))
            }
        }
    }

    private suspend fun DefaultClientWebSocketSession.receiveEvent(type: String): JsonObject {
        repeat(50) {
            val m = receiveJson()
            if (m.str("type") == "event") (m["event"] as? JsonObject)?.takeIf { it.str("event_type") == type }?.let { return it }
        }
        error("no $type event")
    }

    @Test
    fun logbookSourcesAreRedactedForUsers() {
        val visible: (String) -> Boolean = { it != "person.alice" }
        val entry = com.homecore.server.recorder.LogbookEntry(0, "automation.arrive", "Arrive", "automation", null, "triggered", "person.alice entered zone.work")
        val redacted = with(com.homecore.server.recorder.Logbook) { entry.redacted(visible) }
        assertNull(redacted.source)
        assertEquals("Arrive", redacted.name)
        assertEquals("state of light.lamp", with(com.homecore.server.recorder.Logbook) { entry.copy(source = "state of light.lamp").redacted(visible) }.source)
    }

    // ------------------------------------------------------------------ L3, M1

    @Test
    fun usersCannotSendNotificationsOrDismissTheBellExceptThroughTheirOwnPhone() = serverTest { h ->
        withUsers { owner, bob ->
            val me = owner.cmd("auth/current_user").result().jsonObject.str("id")!!
            val ownerPhone = owner.cmd("homecore/mobile/register") { put("device_id", "dev-alice-1"); put("device_name", "Alice phone") }
            assertTrue(ownerPhone.success())
            bob {
                val bobMe = cmd("auth/current_user").result().jsonObject.str("id")!!
                assertTrue(cmd("homecore/mobile/register") { put("device_id", "dev-bob-0001"); put("device_name", "Bob phone") }.success())
                suspend fun call(service: String, domain: String = "notify") = cmd("call_service") { put("domain", domain); put("service", service); put("service_data", buildJsonObject { put("message", "hi") }); put("target", JsonObject(emptyMap())) }
                // Someone else's phone, the default target and the bell are admin-only for a user; his own phone is his.
                assertEquals("unauthorized", call("mobile_app_alice_phone").errorCode())
                assertEquals("unauthorized", call("notify").errorCode())
                assertEquals("unauthorized", call("create", "persistent_notification").errorCode())
                assertEquals("unauthorized", call("dismiss_all", "persistent_notification").errorCode())
                assertTrue(call("mobile_app_bob_phone").success())
                assertEquals("unauthorized", cmd("notify/persistent/dismiss") { put("notification_id", "x") }.errorCode())
                assertTrue(cmd("notify/persistent/list").success())
                assertNotNull(bobMe)
            }
            assertTrue(owner.cmd("call_service") { put("domain", "notify"); put("service", "mobile_app_alice_phone"); put("service_data", buildJsonObject { put("message", "hi") }); put("target", JsonObject(emptyMap())) }.success())
            assertNotNull(me)
        }
    }

    @Test
    fun locationUpdatesTakeOnlyRealNumbers() = serverTest { _ ->
        withUsers { owner, _ ->
            assertTrue(owner.cmd("homecore/mobile/register") { put("device_id", "dev-alice-1"); put("device_name", "Alice phone") }.success())
            suspend fun update(block: JsonObjectBuilder.() -> Unit) = owner.cmd("homecore/mobile/update_location") { put("device_id", "dev-alice-1"); block() }
            assertEquals("invalid_format", update { put("latitude", "10.5"); put("longitude", 10.5) }.errorCode())
            assertEquals("invalid_format", update { put("latitude", "NaN"); put("longitude", 10.5) }.errorCode())
            assertEquals("invalid_format", update { put("latitude", 10.5); put("longitude", 10.5); put("accuracy", "5") }.errorCode())
            assertEquals("invalid_format", update { put("latitude", 10.5); put("longitude", 10.5); put("battery", "50") }.errorCode())
            assertEquals("invalid_format", update { put("latitude", 10.5); put("longitude", 10.5); put("battery", 250) }.errorCode())
            assertEquals("invalid_format", update { put("latitude", 123.0); put("longitude", 10.5) }.errorCode())
            assertEquals("invalid_format", update { put("latitude", kotlinx.serialization.json.JsonUnquotedLiteral("1e999")); put("longitude", 10.5) }.errorCode())
            val ok = update { put("latitude", 10.5); put("longitude", 10.5); put("accuracy", 5); put("battery", 50) }
            assertTrue(ok.success(), ok.toString())
        }
    }
}
