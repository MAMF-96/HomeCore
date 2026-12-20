package com.homecore.server

import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.parameters
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.time.Duration
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Items 4, 5 and 9: WebSocket sessions follow their token, tokens can be listed and revoked, pairing roles, caps. */
class SessionAndTokenTest {

    private fun JsonArray.entry(name: String) = single { it.jsonObject.str("name") == name }.jsonObject

    /** A paired device's name carries the time it paired, so it is found by its prefix. */
    private fun JsonArray.pairedEntry(device: String) = single { it.jsonObject.str("name")?.startsWith("Paired: $device (") == true }.jsonObject

    @Test
    fun revokingAnAccessTokenClosesItsWebSocketSession() = ServerHarness().use { h ->
        testApplication {
            application { homecoreModule(h.ctx) }
            client.onboard(TEST_SETUP_CODE)
            val access = client.passwordLogin("alice", "correct horse").str("access_token")!!
            createClient { install(ClientWebSockets) }.webSocket("/api/websocket") {
                assertTrue(authenticate(access))
                val revoked = client.submitForm("/auth/revoke", parameters { append("token", access) })
                assertEquals(HttpStatusCode.OK, revoked.status)
                assertEquals("auth_invalid", receiveJson().str("type"), "the session is told and closed")
            }
            assertEquals(HttpStatusCode.Unauthorized, client.get("/api/states") { header(HttpHeaders.Authorization, "Bearer $access") }.status)
        }
    }

    @Test
    fun anIdleSessionIsCheckedAgainAndEndsWhenItsTokenExpires() = ServerHarness(
        accessTokenTtl = Duration.ofMillis(1_500), recheckMillis = 50,
    ).use { h ->
        testApplication {
            application { homecoreModule(h.ctx) }
            client.onboard(TEST_SETUP_CODE)
            val access = client.passwordLogin("alice", "correct horse").str("access_token")!!
            createClient { install(ClientWebSockets) }.webSocket("/api/websocket") {
                assertTrue(authenticate(access))
                // No command is sent: the timer alone notices the expiry.
                assertEquals("auth_invalid", receiveJson().str("type"))
            }
        }
    }

    @Test
    fun ownersListTokensWithoutSecretsAndOthersOnlyTheirOwn() = ServerHarness().use { h ->
        testApplication {
            application { homecoreModule(h.ctx) }
            client.onboard(TEST_SETUP_CODE)
            val alice = client.passwordLogin("alice", "correct horse").str("access_token")!!
            var tablet = ""
            var tabletId = ""
            createClient { install(ClientWebSockets) }.webSocket("/api/websocket") {
                assertTrue(authenticate(alice))
                tablet = ask(1, "auth/long_lived_access_token") { put("client_name", "Wall tablet") }["result"]!!.jsonPrimitive.content
                tabletId = ask(2, "auth/list_tokens")["result"]!!.jsonArray.entry("Wall tablet").str("id")!!
                assertTrue(ask(3, "homecore/users/create") {
                    put("username", "bob"); put("password", "bob password"); put("role", "user")
                }.success())
            }
            val bob = client.passwordLogin("bob", "bob password").str("access_token")!!

            createClient { install(ClientWebSockets) }.webSocket("/api/websocket") {
                assertTrue(authenticate(bob))
                val list = ask(1, "auth/list_tokens")["result"]!!.jsonArray
                assertFalse(list.toString().contains("Wall tablet"), "bob does not see alice's token")
                assertTrue(list.toString().contains("\"kind\":\"refresh\""), "bob sees his own refresh token")
                assertEquals("unauthorized", ask(2, "auth/revoke_token") { put("token_id", tabletId) }.errorCode(), "not his: refused")
            }

            createClient { install(ClientWebSockets) }.webSocket("/api/websocket") {
                assertTrue(authenticate(h.owner))
                val list = ask(1, "auth/list_tokens")["result"]!!.jsonArray
                val names = list.map { it.jsonObject.str("name") }
                assertTrue("Wall tablet" in names, "the owner sees every token")
                assertTrue(list.toString().contains("\"kind\":\"legacy\""), "and the legacy owner token")
                assertFalse(list.toString().contains(tablet), "never the secret itself")
                assertFalse(list.toString().contains("password_hash", ignoreCase = true) || list.toString().contains("sha256"))
            }
        }
    }

    @Test
    fun revokingATokenClosesItsSessionsAndRefusesItAfterwards() = ServerHarness().use { h ->
        testApplication {
            application { homecoreModule(h.ctx) }
            client.onboard(TEST_SETUP_CODE)
            val alice = client.passwordLogin("alice", "correct horse").str("access_token")!!
            var tablet = ""
            createClient { install(ClientWebSockets) }.webSocket("/api/websocket") {
                assertTrue(authenticate(alice))
                tablet = ask(1, "auth/long_lived_access_token") { put("client_name", "Wall tablet") }["result"]!!.jsonPrimitive.content
            }
            coroutineScope {
                val ready = CompletableDeferred<Unit>()
                val tabletSession = launch {
                    createClient { install(ClientWebSockets) }.webSocket("/api/websocket") {
                        assertTrue(authenticate(tablet))
                        ready.complete(Unit)
                        assertEquals("auth_invalid", receiveJson().str("type"), "the tablet's session is closed by the revocation")
                    }
                }
                ready.await()
                createClient { install(ClientWebSockets) }.webSocket("/api/websocket") {
                    assertTrue(authenticate(alice))
                    val id = ask(1, "auth/list_tokens")["result"]!!.jsonArray.entry("Wall tablet").str("id")!!
                    assertTrue(ask(2, "auth/revoke_token") { put("token_id", id) }.success())
                }
                tabletSession.join()
            }
            assertEquals(HttpStatusCode.Unauthorized, client.get("/api/states") { header(HttpHeaders.Authorization, "Bearer $tablet") }.status)
        }
    }

    @Test
    fun legacyOwnerTokensAreListedAndRemovable() = ServerHarness().use { h ->
        testApplication {
            application { homecoreModule(h.ctx) }
            var old = ""
            createClient { install(ClientWebSockets) }.webSocket("/api/websocket") {
                assertTrue(authenticate(h.owner))
                old = ask(1, "auth/long_lived_access_token") { put("client_name", "Old tablet") }["result"]!!.jsonPrimitive.content
                val list = ask(2, "auth/list_tokens")["result"]!!.jsonArray
                assertFalse(list.toString().contains(old), "no secret in the listing")
                val id = list.entry("Old tablet").str("id")!!
                assertTrue(ask(3, "auth/revoke_token") { put("token_id", id) }.success())
                assertEquals("not_found", ask(4, "auth/revoke_token") { put("token_id", id) }.errorCode())
            }
            assertEquals(HttpStatusCode.Unauthorized, client.get("/api/states") { header(HttpHeaders.Authorization, "Bearer $old") }.status)
            assertEquals(HttpStatusCode.OK, client.get("/api/states") { header(HttpHeaders.Authorization, "Bearer ${h.owner}") }.status)
        }
    }

    @Test
    fun pairedDevicesGetTheUserRoleByDefaultLastAYearAndNeverMoreThanTheStarter() = ServerHarness().use { h ->
        testApplication {
            application { homecoreModule(h.ctx) }
            client.onboard(TEST_SETUP_CODE)
            val alice = client.passwordLogin("alice", "correct horse").str("access_token")!!
            createClient { install(ClientWebSockets) }.webSocket("/api/websocket") {
                assertTrue(authenticate(alice))
                assertTrue(ask(1, "homecore/users/create") {
                    put("username", "carol"); put("password", "carol password"); put("role", "admin")
                }.success())
            }
            val carol = client.passwordLogin("carol", "carol password").str("access_token")!!

            suspend fun pair(starter: String, role: String?, device: String): io.ktor.client.statement.HttpResponse {
                val start = client.post("/api/pairing/start") { header(HttpHeaders.Authorization, "Bearer $starter") }
                val code = parseJson(start.bodyAsText()).str("code")!!
                return client.postJson("/api/pairing/claim", buildJsonObject {
                    put("code", code); put("device_name", device)
                    if (role != null) put("role", role)
                })
            }

            // Default: a user. It cannot run admin commands.
            val phone = pair(alice, null, "Phone")
            assertEquals(HttpStatusCode.OK, phone.status, phone.bodyAsText())
            val phoneToken = parseJson(phone.bodyAsText()).str("access_token")!!
            createClient { install(ClientWebSockets) }.webSocket("/api/websocket") {
                assertTrue(authenticate(phoneToken))
                assertEquals("unauthorized", ask(1, "homecore/integrations/list").errorCode())
                assertEquals("user", ask(2, "auth/current_user")["result"]!!.jsonObject.str("role"))
            }
            createClient { install(ClientWebSockets) }.webSocket("/api/websocket") {
                assertTrue(authenticate(alice))
                val entry = ask(1, "auth/list_tokens")["result"]!!.jsonArray.pairedEntry("Phone")
                assertEquals("user", entry.str("role"))
            }

            // An admin cannot hand out an owner token, but can hand out an admin one.
            assertEquals(HttpStatusCode.Forbidden, pair(carol, "owner", "Tablet").status)
            assertEquals(HttpStatusCode.OK, pair(carol, "admin", "Tablet").status)
            assertEquals(HttpStatusCode.BadRequest, pair(carol, "superuser", "Tablet").status)

            // The lifetime of a paired device token is one year.
            createClient { install(ClientWebSockets) }.webSocket("/api/websocket") {
                assertTrue(authenticate(alice))
                val expires = Instant.parse(ask(1, "auth/list_tokens")["result"]!!.jsonArray.pairedEntry("Phone").str("expires_at")!!)
                val days = Duration.between(Instant.now(), expires).toDays()
                assertTrue(days in 364..365, "expires in $days days")
            }
        }
    }

    @Test
    fun longLivedTokensAreCappedPerUserAndAFailedClaimKeepsItsCode() = ServerHarness().use { h ->
        testApplication {
            application { homecoreModule(h.ctx) }
            client.onboard(TEST_SETUP_CODE)
            val alice = client.passwordLogin("alice", "correct horse").str("access_token")!!
            createClient { install(ClientWebSockets) }.webSocket("/api/websocket") {
                assertTrue(authenticate(alice))
                repeat(50) { i ->
                    assertTrue(ask(i + 1L, "auth/long_lived_access_token") { put("client_name", "t$i") }.success(), "token $i")
                }
                assertEquals("too_many_tokens", ask(100, "auth/long_lived_access_token") { put("client_name", "one too many") }.errorCode())
            }

            val start = client.post("/api/pairing/start") { header(HttpHeaders.Authorization, "Bearer $alice") }
            val code = parseJson(start.bodyAsText()).str("code")!!
            val refused = client.postJson("/api/pairing/claim", buildJsonObject { put("code", code); put("device_name", "Phone") })
            assertEquals(HttpStatusCode.Forbidden, refused.status)

            // Free one slot: the same code now pairs.
            createClient { install(ClientWebSockets) }.webSocket("/api/websocket") {
                assertTrue(authenticate(alice))
                val id = ask(1, "auth/list_tokens")["result"]!!.jsonArray.entry("t0").str("id")!!
                assertTrue(ask(2, "auth/revoke_token") { put("token_id", id) }.success())
            }
            val claim = client.postJson("/api/pairing/claim", buildJsonObject { put("code", code); put("device_name", "Phone") })
            assertEquals(HttpStatusCode.OK, claim.status, claim.bodyAsText())
            assertEquals(HttpStatusCode.Forbidden, client.postJson("/api/pairing/claim", buildJsonObject { put("code", code); put("device_name", "Again") }).status)
        }
    }
}
