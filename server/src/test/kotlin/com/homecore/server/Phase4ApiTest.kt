package com.homecore.server

import com.homecore.server.notify.SmtpClient
import com.homecore.server.notify.SmtpException
import com.homecore.server.notify.SmtpSecurity
import com.homecore.server.notify.SmtpSettings
import com.homecore.server.system.UpdateChecker
import com.sun.net.httpserver.HttpServer
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.get
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.assertFailsWith
import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets

/** Phase 4 over the wire: admin gating, backup commands and download token, notify targets, location privacy, energy, update check, SMTP. */
class Phase4ApiTest {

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

    /** Onboards the owner and runs [block] on an owner socket; a second user `bob` exists afterwards. */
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

    @Test
    fun adminOnlyCommandsAreRefusedToUsers() = serverTest { _ ->
        withUsers { _, bob ->
            bob {
                for (type in listOf("backup/list", "backup/create", "backup/restore", "backup/download-token", "notify/targets/list", "notify/targets/upsert",
                    "system_health/info", "energy/save_prefs", "update/configure", "homecore/wireguard/generate", "config/entity_registry/update",
                    "config/area_registry/create", "homecore/zones/create", "config/floor_registry/create")) {
                    assertEquals("unauthorized", cmd(type).errorCode(), type)
                }
                // Reads that every user may do.
                assertTrue(cmd("config/area_registry/list").success())
                assertTrue(cmd("logbook/get_events") { put("start_time", "2020-01-01T00:00:00Z") }.success())
            }
        }
    }

    @Test
    fun backupCreateListDownloadTokenAndRestoreStaging() = serverTest { h ->
        withUsers { owner, _ ->
            val created = owner.cmd("backup/create") { put("password", "a long password") }
            assertTrue(created.success(), created.toString())
            val slug = created.result().jsonObject.str("slug")!!
            assertTrue(created.result().jsonObject["encrypted"]!!.jsonPrimitive.content == "true")
            assertEquals(1, owner.cmd("backup/list").result().jsonObject["backups"]!!.jsonArray.size)
            // Short password is refused.
            assertEquals("invalid_format", owner.cmd("backup/create") { put("password", "short") }.errorCode())

            val token = owner.cmd("backup/download-token") { put("slug", slug) }.result().jsonObject.str("token")!!
            val first = client.get("/api/backup/download/$token")
            assertEquals(HttpStatusCode.OK, first.status)
            assertEquals(HttpStatusCode.NotFound, client.get("/api/backup/download/$token").status, "token is single use")
            assertEquals(HttpStatusCode.NotFound, client.get("/api/backup/download/nope").status)
            assertEquals(HttpStatusCode.NotFound, client.get("/api/backup/download/..%2F..%2Fetc").status)

            // Restore needs confirmation and the right password.
            assertEquals("invalid_format", owner.cmd("backup/restore") { put("slug", slug) }.errorCode())
            assertEquals("password_required", owner.cmd("backup/restore") { put("slug", slug); put("confirm", true) }.errorCode())
            assertEquals("bad_password", owner.cmd("backup/restore") { put("slug", slug); put("confirm", true); put("password", "wrong password") }.errorCode())
            assertEquals(0, h.restarts.get())
            val staged = owner.cmd("backup/restore") { put("slug", slug); put("confirm", true); put("password", "a long password") }
            assertTrue(staged.success(), staged.toString())
            assertTrue(owner.cmd("backup/list").result().jsonObject["restore_pending"]!!.jsonPrimitive.content == "true")
            withTimeout(5_000) { while (h.restarts.get() == 0) delay(50) }
            assertTrue(owner.cmd("backup/cancel_restore").success())
            assertEquals(1, owner.cmd("backup/list").result().jsonObject["backups"]!!.jsonArray.size)
            assertTrue(owner.cmd("backup/delete") { put("slug", slug) }.success())
            assertEquals("not_found", owner.cmd("backup/delete") { put("slug", slug) }.errorCode())
        }
    }

    @Test
    fun scheduleNeedsPasswordWhenEncrypted() = serverTest { _ ->
        withUsers { owner, _ ->
            assertEquals("invalid_format", owner.cmd("backup/schedule/set") { put("enabled", true) }.errorCode())
            val set = owner.cmd("backup/schedule/set") { put("enabled", true); put("password", "schedule password"); put("retention", 3) }
            assertTrue(set.success(), set.toString())
            val s = set.result().jsonObject
            assertEquals("true", s["has_password"]!!.jsonPrimitive.content)
            assertEquals(3, s["retention"]!!.jsonPrimitive.content.toInt())
            assertFalse(s.toString().contains("schedule password"))
        }
    }

    @Test
    fun notifyTargetsAreRedactedAndDeliverToAFakeWebhook() = serverTest { h ->
        val received = java.util.concurrent.LinkedBlockingQueue<Pair<String?, String>>()
        val http = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        http.createContext("/hook") { ex ->
            received.add(ex.requestHeaders.getFirst("Authorization") to ex.requestBody.readBytes().decodeToString())
            ex.sendResponseHeaders(200, -1); ex.close()
        }
        http.start()
        try {
            withUsers { owner, _ ->
                val local = "http://127.0.0.1:${http.address.port}/hook"
                // A credential never goes over plain http, not even to the LAN (L7); a LAN webhook without one may.
                assertEquals("invalid_format", owner.cmd("notify/targets/upsert") {
                    put("name", "hook"); put("kind", "webhook"); put("options", buildJsonObject { put("url", local); put("token", "s3cret-token") })
                }.errorCode())
                assertEquals("invalid_format", owner.cmd("notify/targets/upsert") {
                    put("name", "tg"); put("kind", "telegram"); put("options", buildJsonObject { put("bot_token", "123:abc"); put("chat_id", "1"); put("api_url", local) })
                }.errorCode())
                assertEquals("invalid_format", owner.cmd("notify/targets/upsert") {
                    put("name", "pub"); put("kind", "webhook"); put("options", buildJsonObject { put("url", "http://hooks.example.com/x") })
                }.errorCode())
                // With https the secret is stored, never listed, and a save of the redacted entry keeps it.
                val secure = "https://hooks.example.com/hook"
                val up = owner.cmd("notify/targets/upsert") {
                    put("name", "secure"); put("kind", "webhook")
                    put("options", buildJsonObject { put("url", secure + "?token=abc123"); put("token", "s3cret-token") })
                }
                assertTrue(up.success(), up.toString())
                assertFalse(up.toString().contains("s3cret-token"))
                assertFalse(up.toString().contains("abc123"))
                assertFalse(owner.cmd("notify/targets/list").toString().contains("s3cret-token"))
                val shown = owner.cmd("notify/targets/list").result().jsonObject["targets"]!!.jsonArray.first { it.jsonObject["name"]!!.jsonPrimitive.content == "secure" }.jsonObject["options"]!!.jsonObject
                val again = owner.cmd("notify/targets/upsert") {
                    put("name", "secure"); put("kind", "webhook")
                    put("options", buildJsonObject { put("url", shown["url"]!!.jsonPrimitive.content); put("token", shown["token"]!!.jsonPrimitive.content) })
                }
                assertTrue(again.success(), again.toString())
                val stored = h.notifyTargets.list().first { it.name == "secure" }.options
                assertEquals("s3cret-token", stored["token"], "the redacted marker is never stored")
                assertEquals(secure + "?token=abc123", stored["url"], "a redacted URL sent back keeps the stored one")
                // A placeholder with nothing stored behind it is refused.
                assertEquals("invalid_format", owner.cmd("notify/targets/upsert") {
                    put("name", "fresh"); put("kind", "webhook"); put("options", buildJsonObject { put("url", secure); put("token", "REDACTED") })
                }.errorCode())
                assertTrue(owner.cmd("notify/targets/delete") { put("name", "secure") }.success())

                // Delivery to a LAN webhook without credentials.
                assertTrue(owner.cmd("notify/targets/upsert") {
                    put("name", "hook"); put("kind", "webhook"); put("default", true); put("options", buildJsonObject { put("url", local) })
                }.success())
                assertTrue(owner.cmd("notify/targets/test") { put("name", "hook") }.success())
                val (auth, body) = received.poll(5, java.util.concurrent.TimeUnit.SECONDS)!!
                assertNull(auth)
                assertTrue(body.contains("Test notification"))
                // Via the notify service with a title and actions.
                h.entities.services.call("notify", "hook", JsonObject(mapOf("message" to JsonPrimitive("hi"), "title" to JsonPrimitive("T"))))
                assertTrue(received.poll(5, java.util.concurrent.TimeUnit.SECONDS)!!.second.contains("\"hi\""))
                assertEquals("invalid_format", owner.cmd("notify/targets/upsert") { put("name", "mobile_app_x"); put("kind", "webhook"); put("options", buildJsonObject { put("url", "http://x") }) }.errorCode())
                assertTrue(owner.cmd("notify/targets/delete") { put("name", "hook") }.success())
            }
        } finally { http.stop(0) }
    }

    @Test
    fun locationPrivacyForUsersAndMobileThrottling() = serverTest { h ->
        withUsers { owner, bob ->
            val me = owner.cmd("auth/current_user").result().jsonObject.str("id")!!
            val device = owner.cmd("homecore/mobile/register") { put("device_id", "dev-alice-1"); put("device_name", "Alice phone") }
            assertTrue(device.success(), device.toString())
            val tracker = device.result().jsonObject.str("tracker")!!
            assertTrue(owner.cmd("homecore/persons/create") { put("name", "Alice"); put("user_id", me); put("device_trackers", kotlinx.serialization.json.JsonArray(listOf(JsonPrimitive(tracker)))) }.success())
            val loc = owner.cmd("homecore/mobile/update_location") { put("device_id", "dev-alice-1"); put("latitude", 10.5); put("longitude", 10.5); put("accuracy", 5) }
            assertTrue(loc.success(), loc.toString())
            assertEquals("true", loc.result().jsonObject["applied"]!!.jsonPrimitive.content)
            // A second report straight away, barely moved, is throttled.
            assertEquals("false", owner.cmd("homecore/mobile/update_location") { put("device_id", "dev-alice-1"); put("latitude", 10.50001); put("longitude", 10.5) }.result().jsonObject["applied"]!!.jsonPrimitive.content)

            fun attrs(states: JsonObject, id: String) = states.let { (it.result() as kotlinx.serialization.json.JsonArray).first { s -> s.jsonObject.str("entity_id") == id }.jsonObject["attributes"]!!.jsonObject }
            val adminView = owner.cmd("get_states")
            assertNotNull(attrs(adminView, tracker)["latitude"], "the admin sees coordinates")
            bob {
                val states = cmd("get_states")
                val t = attrs(states, tracker)
                assertNull(t["latitude"]); assertNull(t["longitude"])
                val person = (states.result() as kotlinx.serialization.json.JsonArray).first { it.jsonObject.str("entity_id") == "person.alice" }.jsonObject
                assertEquals("not_home", person.str("state"))
                assertNull(person["attributes"]!!.jsonObject["latitude"])
                // Bob cannot report for Alice's device, nor read her history.
                assertFalse(cmd("homecore/mobile/update_location") { put("device_id", "dev-alice-1"); put("latitude", 1.0); put("longitude", 1.0) }.success())
                assertFalse(cmd("homecore/mobile/subscribe_notifications") { put("device_id", "dev-alice-1") }.success())
                val hist = cmd("history/history_during_period") { put("start_time", "2020-01-01T00:00:00Z"); put("entity_ids", kotlinx.serialization.json.JsonArray(listOf(JsonPrimitive(tracker)))) }
                assertTrue(hist.success())
                assertFalse(hist.toString().contains("10.5"))
            }
        }
    }

    @Test
    fun energyPrefsAreValidatedAndPersisted() = serverTest { _ ->
        withUsers { owner, _ ->
            assertEquals("invalid_format", owner.cmd("energy/save_prefs") { put("prefs", buildJsonObject { put("solar", kotlinx.serialization.json.JsonArray(listOf(JsonPrimitive("not an id")))) }) }.errorCode())
            val ok = owner.cmd("energy/save_prefs") { put("prefs", buildJsonObject { put("solar", kotlinx.serialization.json.JsonArray(listOf(JsonPrimitive("sensor.pv_energy")))); put("currency", "EGP") }) }
            assertTrue(ok.success(), ok.toString())
            val got = owner.cmd("energy/get_prefs").result().jsonObject
            assertEquals("EGP", got.str("currency"))
            assertEquals("sensor.pv_energy", got["solar"]!!.jsonArray[0].jsonPrimitive.content)
            val data = owner.cmd("energy/get_data") { put("start_time", "2024-01-01T00:00:00Z"); put("end_time", "2024-01-02T00:00:00Z") }
            assertTrue(data.success(), data.toString())
        }
    }

    @Test
    fun registryUpdatePersistsAndSystemHealthWorks() = serverTest { h ->
        withUsers { owner, _ ->
            h.entities.states.set("light.lamp", "on")
            h.entities.registries.getOrCreateEntity("light", "test", "lamp-1", "lamp")
            val area = owner.cmd("config/area_registry/create") { put("name", "Kitchen") }
            assertTrue(area.success(), area.toString())
            val areaId = area.result().jsonObject.str("area_id")!!
            val upd = owner.cmd("config/entity_registry/update") { put("entity_id", "light.lamp"); put("name", "Lamp 2"); put("area_id", areaId); put("hidden_by", "user") }
            assertTrue(upd.success(), upd.toString())
            val list = owner.cmd("config/entity_registry/list").result().jsonArray.first { it.jsonObject.str("entity_id") == "light.lamp" }.jsonObject
            assertEquals(areaId, list.str("area_id"))
            val health = owner.cmd("system_health/info").result().jsonObject
            assertNotNull(health["homecore"])
            assertTrue(owner.cmd("repairs/list").success())
            assertEquals("not_supported", owner.cmd("update/configure") { put("enabled", true) }.errorCode())
        }
    }

    // ------------------------------------------------------------------ update check, SMTP

    @Test
    fun updateCheckReadsAFakeGithubAndIsOffByDefault() = runBlocking<Unit> {
        val gh = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        gh.createContext("/repos/acme/home/releases/latest") { ex ->
            val body = """{"tag_name":"v99.0.0","html_url":"https://github.com/acme/home/releases/tag/v99.0.0","name":"Big","body":"notes"}""".toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong()); ex.responseBody.write(body); ex.close()
        }
        gh.start()
        val http = io.ktor.client.HttpClient(io.ktor.client.engine.cio.CIO)
        try {
            ServerHarness().use { h ->
                val checker = UpdateChecker(h.entities, com.homecore.smarthome.storage.InMemoryKeyValueStore(), http, "1.0.0", apiBase = "http://127.0.0.1:${gh.address.port}")
                assertFalse(checker.state().enabled)
                assertFailsWith<IllegalStateException> { checker.check() }
                assertFailsWith<IllegalArgumentException> { checker.configure(true, "not a repo") }
                checker.configure(true, "acme/home")
                val s = checker.check()
                assertEquals("99.0.0", s.latestVersion)
                assertEquals("on", h.entities.states.get("update.homecore_server")?.state)
                assertTrue(UpdateChecker.isNewer("1.10.0", "1.9.3"))
                assertFalse(UpdateChecker.isNewer("1.0.0-rc1", "1.0.0"))
            }
        } finally { gh.stop(0); http.close() }
    }

    /** A one-connection SMTP server on loopback; records the conversation. */
    private class FakeSmtp(val advertiseStartTls: Boolean = false) : AutoCloseable {
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val lines = java.util.concurrent.CopyOnWriteArrayList<String>()
        val thread = Thread {
            runCatching {
                server.accept().use { s ->
                    val r = s.getInputStream().bufferedReader(); val w = s.getOutputStream().writer()
                    fun say(t: String) { w.write(t + "\r\n"); w.flush() }
                    say("220 fake ESMTP")
                    var data = false
                    while (true) {
                        val l = r.readLine() ?: break
                        lines += l
                        if (data) { if (l == ".") { data = false; say("250 queued") }; continue }
                        when {
                            l.startsWith("EHLO") -> { w.write("250-fake\r\n"); if (advertiseStartTls) w.write("250-STARTTLS\r\n"); w.write("250 AUTH PLAIN LOGIN\r\n"); w.flush() }
                            l.startsWith("AUTH") -> say("235 ok")
                            l.startsWith("MAIL") || l.startsWith("RCPT") -> say("250 ok")
                            l == "DATA" -> { data = true; say("354 go") }
                            l == "QUIT" -> { say("221 bye"); break }
                            else -> say("250 ok")
                        }
                    }
                }
            }
        }.also { it.isDaemon = true; it.start() }
        override fun close() { server.close() }
    }

    @Test
    fun smtpSendsToLoopbackAndRefusesDowngradeAndInjection() {
        FakeSmtp().use { smtp ->
            SmtpClient.send(SmtpSettings("127.0.0.1", smtp.server.localPort, SmtpSecurity.NONE, "u", "pw", "a@example.com", listOf("b@example.com")), "Hello", "Body line")
            smtp.thread.join(5_000)
            assertTrue(smtp.lines.any { it.startsWith("MAIL FROM:<a@example.com>") }, smtp.lines.toString())
            assertTrue(smtp.lines.any { it.startsWith("Subject:") })
        }
        // STARTTLS requested, server does not offer it: refused before any credential or mail is sent.
        FakeSmtp(advertiseStartTls = false).use { smtp ->
            assertFailsWith<SmtpException> {
                SmtpClient.send(SmtpSettings("127.0.0.1", smtp.server.localPort, SmtpSecurity.STARTTLS, "u", "secret-pw", "a@example.com", listOf("b@example.com")), "x", "y")
            }
            smtp.thread.join(5_000)
            assertTrue(smtp.lines.none { it.startsWith("AUTH") || it.startsWith("MAIL") }, smtp.lines.toString())
            assertTrue(smtp.lines.none { it.contains("secret-pw") })
        }
        assertFailsWith<SmtpException> { SmtpClient.send(SmtpSettings("127.0.0.1", 1, SmtpSecurity.NONE, null, null, "a@example.com", listOf("b@example.com")), "x\r\nBcc: evil@example.com", "y") }
        assertFailsWith<SmtpException> { SmtpClient.send(SmtpSettings("127.0.0.1", 1, SmtpSecurity.NONE, null, null, "a@example.com", listOf("b@example.com\r\nRCPT TO:<evil@example.com>")), "x", "y") }
        // Credentials never go over plain text to a non-loopback host.
        assertFailsWith<SmtpException> { SmtpClient.send(SmtpSettings("192.0.2.1", 25, SmtpSecurity.NONE, "u", "pw", "a@example.com", listOf("b@example.com")), "x", "y") }
    }
}
