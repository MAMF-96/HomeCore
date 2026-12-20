package com.homecore.server

import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.add
import java.time.Instant
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Item 6 (history bounds and errors) and item 8 (integration passwords and the redaction marker). */
class HistoryAndIntegrationsTest {

    private fun ago(seconds: Long): String = Instant.now().minusSeconds(seconds).toString()

    @Test
    fun historyRequestsAreBoundedAndBadInputIsRefused() = ServerHarness().use { h ->
        testApplication {
            application { homecoreModule(h.ctx) }
            val start = ago(120)
            val tooMany = (1..101).joinToString(",") { "switch.p$it" }
            val refusedIds = client.get("/api/history/period/$start?filter_entity_id=$tooMany") { header(HttpHeaders.Authorization, "Bearer ${h.owner}") }
            assertEquals(HttpStatusCode.BadRequest, refusedIds.status, refusedIds.bodyAsText())
            val backwards = client.get("/api/history/period/$start?end_time=${ago(600)}") { header(HttpHeaders.Authorization, "Bearer ${h.owner}") }
            assertEquals(HttpStatusCode.BadRequest, backwards.status, backwards.bodyAsText())
            // A span over 31 days is clamped, not refused.
            val wide = client.get("/api/history/period/${ago(40L * 86_400)}?end_time=${Instant.now()}") { header(HttpHeaders.Authorization, "Bearer ${h.owner}") }
            assertEquals(HttpStatusCode.OK, wide.status, wide.bodyAsText())

            createClient { install(ClientWebSockets) }.webSocket("/api/websocket") {
                assertTrue(authenticate(h.owner))
                assertEquals("invalid_entity_ids", ask(1, "history/history_during_period") {
                    put("start_time", start); putJsonArray("entity_ids") { add(1) }
                }.errorCode())
                assertEquals("invalid_entity_ids", ask(2, "history/history_during_period") {
                    put("start_time", start); put("entity_ids", buildJsonObject { put("a", "b") })
                }.errorCode())
                assertEquals("too_many_entities", ask(3, "history/history_during_period") {
                    put("start_time", start); putJsonArray("entity_ids") { tooMany.split(',').forEach { add(it) } }
                }.errorCode())
                assertEquals("invalid_end_time", ask(4, "history/history_during_period") {
                    put("start_time", start); put("end_time", ago(600))
                }.errorCode())
                assertTrue(ask(5, "history/history_during_period") {
                    put("start_time", ago(40L * 86_400)); put("end_time", Instant.now().toString())
                }.success(), "a span over 31 days is clamped")
            }
        }
    }

    @Test
    fun aResultOverTheRowCapIsAnErrorNotATruncation() = ServerHarness(maxRows = 2).use { h ->
        h.entities.states.set("switch.fake_plug", "on")
        h.entities.states.set("switch.fake_plug", "off")
        h.entities.states.set("switch.fake_plug", "on")
        runBlocking { h.recorder.flush() }
        testApplication {
            application { homecoreModule(h.ctx) }
            val start = ago(600)
            val rest = client.get("/api/history/period/$start?filter_entity_id=switch.fake_plug") { header(HttpHeaders.Authorization, "Bearer ${h.owner}") }
            assertEquals(HttpStatusCode.BadRequest, rest.status, rest.bodyAsText())
            assertTrue(rest.bodyAsText().contains("more than 2 rows"))
            createClient { install(ClientWebSockets) }.webSocket("/api/websocket") {
                assertTrue(authenticate(h.owner))
                val result = ask(1, "history/history_during_period") { put("start_time", start); putJsonArray("entity_ids") { add("switch.fake_plug") } }
                assertEquals("too_large", result.errorCode(), result.toString())
            }
        }
    }

    // ------------------------------------------------------------------ item 8

    @Test
    fun storedPasswordsFollowTheirAddressAndTheRedactionMarkerKeepsWhatIsStored() = ServerHarness().use { h ->
        testApplication {
            application { homecoreModule(h.ctx) }
            createClient { install(ClientWebSockets) }.webSocket("/api/websocket") {
                assertTrue(authenticate(h.owner))
                suspend fun upsert(id: Int, config: JsonObject): JsonObject = ask(id.toLong(), "homecore/integrations/upsert") { put("config", config) }
                fun cfg(host: String, name: String = "Broker", password: String? = null) = buildJsonObject {
                    put("id", "mqtt-main"); put("kind", "MQTT"); put("name", name); put("host", host)
                    if (password != null) put("password", password)
                }

                assertTrue(upsert(1, cfg("10.0.0.5", password = "sup3r")).success())

                // The redaction marker (what `list` shows) is not a new password: the stored one stays.
                assertTrue(upsert(2, cfg("10.0.0.5", name = "Renamed", password = "REDACTED")).success())
                assertEquals("sup3r", h.hub.integrationConfigs().single().password)

                // Moving the integration to another host without a password is refused; nothing changes.
                assertEquals("invalid_format", upsert(3, cfg("10.0.0.9")).errorCode())
                assertEquals("10.0.0.5", h.hub.integrationConfigs().single().host)

                // The marker does not count as a password when the address changes either.
                assertEquals("invalid_format", upsert(4, cfg("10.0.0.9", password = "REDACTED")).errorCode())
                assertEquals("sup3r", h.hub.integrationConfigs().single().password)

                // With a password sent for the new address, the update goes through.
                assertTrue(upsert(5, cfg("10.0.0.9", password = "new secret")).success())
                val stored = h.hub.integrationConfigs().single()
                assertEquals("10.0.0.9", stored.host)
                assertEquals("new secret", stored.password)
            }
        }
    }

    @Test
    fun secretOptionsAreRedactedInListsAndKeptWhenSentBackAsTheMarker() = ServerHarness().use { h ->
        testApplication {
            application { homecoreModule(h.ctx) }
            createClient { install(ClientWebSockets) }.webSocket("/api/websocket") {
                assertTrue(authenticate(h.owner))
                fun cfg(url: String, name: String = "Family") = buildJsonObject {
                    put("id", "cal-main"); put("kind", "CALENDAR"); put("name", name); put("host", "calendar.example.com"); put("enabled", false)
                    put("options", buildJsonObject { put("url", url); put("mode", "ical") })
                }
                val saved = ask(1, "homecore/integrations/upsert") { put("config", cfg("https://calendar.example.com/feed.ics?token=s3cret")) }
                assertTrue(saved.success(), saved.toString())
                assertTrue("s3cret" !in saved.toString())
                assertTrue("s3cret" !in ask(2, "homecore/integrations/list") {}.toString())

                // What `list` shows (the marker) is not a new URL.
                assertTrue(ask(3, "homecore/integrations/upsert") { put("config", cfg("REDACTED", name = "Renamed")) }.success())
                val stored = h.hub.integrationConfigs().single()
                assertEquals("https://calendar.example.com/feed.ics?token=s3cret", stored.options["url"])
                assertEquals("Renamed", stored.name)

                // Bad input is refused before anything runs.
                assertEquals("invalid_format", ask(4, "homecore/integrations/hue_pair") { put("host", "") }.errorCode())
            }
        }
    }
}
