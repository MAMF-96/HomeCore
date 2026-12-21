package com.homecore.server

import com.homecore.server.assist.TcpWyomingTransport
import com.homecore.server.media.MediaContent
import com.homecore.server.media.MediaService
import com.homecore.server.media.UrlSigner
import com.homecore.smarthome.assist.PcmAudio
import com.homecore.smarthome.assist.WyomingClient
import com.homecore.smarthome.assist.WyomingCodec
import com.homecore.smarthome.assist.WyomingEndpoint
import com.homecore.smarthome.assist.WyomingEvent
import com.homecore.smarthome.assist.WyomingSource
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsBytes
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets

/** Phase 5 over the wire: Assist, the pipeline with a fake Wyoming server, alarm codes, media URLs and plugins. */
class Phase5ApiTest {

    private fun serverTest(block: suspend ApplicationTestBuilder.(ServerHarness) -> Unit) {
        ServerHarness().use { harness ->
            testApplication {
                application { homecoreModule(harness.ctx) }
                startApplication()
                harness.hub.connect()
                com.homecore.server.assist.SpeechService.install(harness.ctx)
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

    // ------------------------------------------------------------------ Assist

    @Test
    fun conversationActsAndAdminCommandsAreGated() = serverTest { h ->
        withUsers { owner, bob ->
            val r = owner.cmd("conversation/process") { put("text", "turn on the fake plug") }
            assertTrue(r.success(), r.toString())
            val response = r.result().jsonObject["response"]!!.jsonObject
            assertEquals("action_done", response["response_type"]!!.jsonPrimitive.content)
            assertEquals(listOf("switch.fake_plug"), h.fakeCalls.flatMap { it.entityIds })

            bob {
                assertTrue(cmd("conversation/process") { put("text", "what is the fake plug") }.success())
                for (t in listOf("assist/settings/set", "assist/expose/set", "homecore/plugins/install", "homecore/plugins/list", "homecore/virtual/create",
                    "alarm_control_panel/codes/set", "homecore/suggestions/list", "repairs/fix", "homecore/plugins/keys/add")) {
                    assertEquals("unauthorized", cmd(t).errorCode(), t)
                }
            }
        }
    }

    @Test
    fun pipelineStreamsEvents() = serverTest { _ ->
        withUsers { owner, _ ->
            val id = 900L
            owner.sendJson(buildJsonObject {
                put("id", id); put("type", "assist_pipeline/run"); put("start_stage", "intent"); put("end_stage", "intent")
                putJsonObject("input") { put("text", "turn on the fake plug") }
            })
            val types = mutableListOf<String>()
            while (true) {
                val m = owner.receiveJson()
                if (m["id"]?.jsonPrimitive?.content != id.toString()) continue
                if (m.str("type") == "result") { assertTrue(m.success()); continue }
                val t = m["event"]!!.jsonObject.str("type")!!
                types += t
                if (t == "run-end") break
            }
            assertEquals(listOf("run-start", "intent-start", "intent-end", "run-end"), types)
        }
    }

    @Test
    fun speechPipelineThroughFakeWyoming() = serverTest { h ->
        FakeWyoming("turn on the fake plug").use { fake ->
            withUsers { owner, _ ->
                assertTrue(owner.cmd("assist/settings/set") {
                    putJsonObject("settings") {
                        putJsonObject("stt") { put("host", "127.0.0.1"); put("port", fake.port) }
                        putJsonObject("tts") { put("host", "127.0.0.1"); put("port", fake.port); put("voice", "en_US-lessac") }
                    }
                }.success())
                h.automation.assist.stt = WyomingClient(TcpWyomingTransport(), WyomingEndpoint("127.0.0.1", fake.port))
                h.automation.assist.tts = WyomingClient(TcpWyomingTransport(), WyomingEndpoint("127.0.0.1", fake.port, voice = "en_US-lessac"))
                val id = 901L
                owner.sendJson(buildJsonObject {
                    put("id", id); put("type", "assist_pipeline/run"); put("start_stage", "stt"); put("end_stage", "tts")
                    putJsonObject("input") { put("audio", Base64.getEncoder().encodeToString(ByteArray(6400) { (it % 7).toByte() })) }
                })
                val events = mutableMapOf<String, JsonObject>()
                while (true) {
                    val m = owner.receiveJson()
                    if (m["id"]?.jsonPrimitive?.content != id.toString() || m.str("type") == "result") continue
                    val e = m["event"]!!.jsonObject
                    events[e.str("type")!!] = e["data"]!!.jsonObject
                    if (e.str("type") == "run-end") break
                }
                assertNull(events["error"], events.toString())
                assertEquals("turn on the fake plug", events["stt-end"]!!["stt_output"]!!.jsonObject.str("text"))
                assertEquals(listOf("switch.fake_plug"), h.fakeCalls.flatMap { it.entityIds })
                val url = events["tts-end"]!!["tts_output"]!!.jsonObject.str("url")!!
                assertTrue(url.startsWith("/api/media/"))
                val wav = client.get(url).bodyAsBytes()
                assertEquals("RIFF", wav.copyOfRange(0, 4).decodeToString())
                assertEquals(6400, fake.audioReceived)
                assertEquals("en_US-lessac", fake.lastVoice)
            }
        }
    }

    @Test
    fun wyomingClientRoundTripOverTcp() = runBlocking {
        FakeWyoming("hello there").use { fake ->
            val client = WyomingClient(TcpWyomingTransport(), WyomingEndpoint("127.0.0.1", fake.port))
            assertEquals("hello there", client.transcribe(PcmAudio(16000, 2, 1, ByteArray(10_000)), "en"))
            val pcm = client.synthesize("Hi", "voice-a", "en")
            assertEquals(22050, pcm.rate)
            assertContentEquals(FakeWyoming.SPEECH, pcm.pcm)
        }
    }

    // ------------------------------------------------------------------ alarm codes

    @Test
    fun alarmCodesAreNeverReturned() = serverTest { _ ->
        withUsers { owner, _ ->
            val created = owner.cmd("homecore/virtual/create") {
                putJsonObject("config") { put("domain", "alarm_control_panel"); put("name", "House"); put("code", "4321") }
            }
            assertTrue(created.success(), created.toString())
            val list = owner.cmd("homecore/virtual/list").toString()
            assertFalse("4321" in list)
            assertTrue("has_code" in list)
            val bad = owner.cmd("call_service") { put("domain", "alarm_control_panel"); put("service", "alarm_arm_home"); putJsonObject("service_data") { put("entity_id", "alarm_control_panel.house"); put("code", "0000") } }
            assertEquals("service_failed", bad.errorCode())
            assertFalse("0000" in bad.toString())
            assertTrue(owner.cmd("call_service") { put("domain", "alarm_control_panel"); put("service", "alarm_arm_home"); putJsonObject("service_data") { put("entity_id", "alarm_control_panel.house"); put("code", "4321") } }.success())
            val states = owner.cmd("get_states").toString()
            assertFalse("4321" in states)
            assertTrue(owner.cmd("alarm_control_panel/codes/set") { put("entity_id", "alarm_control_panel.house"); put("name", "bob"); put("code", "5555") }.success())
            assertFalse("5555" in owner.cmd("homecore/virtual/list").toString())
        }
    }

    // ------------------------------------------------------------------ media

    @Test
    fun mediaBrowsingIsTraversalSafeAndUrlsExpire() = serverTest { h ->
        val dir = Files.createDirectories(h.mediaDir.resolve("Music"))
        Files.write(dir.resolve("song.mp3"), byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), 3, 0, 0, 0, 0, 0, 0))
        Files.write(dir.resolve("notes.html"), "<script>alert(1)</script>".toByteArray())
        Files.write(dir.resolve(".hidden.mp3"), byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte()))
        val outside = Files.createTempFile("secret", ".mp3").also { Files.write(it, byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte())) }
        runCatching { Files.createSymbolicLink(dir.resolve("escape.mp3"), outside) }
        withUsers { owner, bob ->
            val root = owner.cmd("media_source/browse_media").result().jsonObject
            assertEquals("${MediaService.LOCAL}/", root["children"]!!.jsonArray.single().jsonObject.str("media_content_id"))
            val music = owner.cmd("media_source/browse_media") { put("media_content_id", "${MediaService.LOCAL}/Music") }.result().jsonObject
            val names = music["children"]!!.jsonArray.map { it.jsonObject.str("title") }
            assertEquals(listOf("song.mp3"), names) // not the HTML, not the hidden file, not the symlink out
            for (bad in listOf("../", "Music/../../", "Music/../../etc/passwd", "/etc", "Music/escape.mp3", "Music\\..\\x", ".hidden.mp3")) {
                assertEquals("not_found", owner.cmd("media_source/resolve_media") { put("media_content_id", "${MediaService.LOCAL}/$bad") }.errorCode(), bad)
            }
            bob {
                val r = cmd("media_source/resolve_media") { put("media_content_id", "${MediaService.LOCAL}/Music/song.mp3") }.result().jsonObject
                assertEquals("audio/mpeg", r.str("mime_type"))
                val res = client.get(r.str("url")!!)
                assertEquals(HttpStatusCode.OK, res.status)
                assertEquals("nosniff", res.headers["X-Content-Type-Options"])
                assertEquals(HttpStatusCode.NotFound, client.get(r.str("url")!!.dropLast(2) + "xx").status)
            }
            assertEquals("not_found", owner.cmd("media_player/browse_media") { put("entity_id", "media_player.nope") }.errorCode())
        }
        Files.deleteIfExists(outside)
    }

    @Test
    fun signedUrlsExpire() {
        var now = 1_000L
        val signer = UrlSigner(ByteArray(32) { 1 }) { now }
        val token = signer.sign("f", "a/b.mp3", 300)
        assertEquals("f" to "a/b.mp3", signer.verify(token))
        now += 299
        assertNotNull(signer.verify(token))
        now += 1
        assertNull(signer.verify(token))
        // Another key does not accept it, and a changed payload breaks the signature.
        assertNull(UrlSigner(ByteArray(32) { 2 }) { 1_000L }.verify(token))
        val forged = Base64.getUrlEncoder().withoutPadding().encodeToString("f|99999999|../../etc/passwd".toByteArray()) + "." + token.substringAfter('.')
        assertNull(signer.verify(forged))
    }

    @Test
    fun speechIsServedAndExpires() {
        val dir = Files.createTempDirectory("media")
        var now = 0L
        val media = MediaService(dir, UrlSigner { now / 1000 }, nowMs = { now })
        val id = media.putSpeech(byteArrayOf(1, 2, 3))
        val path = media.resolve(id).first
        val served = media.serve(path.removePrefix("/api/media/"))
        assertTrue(served is MediaContent.Bytes)
        now += 301_000
        assertNull(media.serve(path.removePrefix("/api/media/")))
        assertEquals("audio/wav", MediaService.sniff("RIFF\u0000\u0000\u0000\u0000WAVE".toByteArray()))
        assertNull(MediaService.sniff("<html>".toByteArray()))
        dir.toFile().deleteRecursively()
    }

    // ------------------------------------------------------------------ plugins

    private val pluginYaml = """
        id: kitchen_pack
        name: Kitchen pack
        name_ar: حزمة المطبخ
        version: 1.0.0
        author: Example
        description: Blueprint, dashboard, entities
        permissions: [blueprints, dashboards, cards, template_entities, virtual_entities, sentences]
        blueprints:
          - file: motion_light
            yaml: |
              blueprint:
                name: Plugin motion light
                domain: automation
                input:
                  motion: {}
                  light: {}
              trigger:
                - platform: state
                  entity_id: !input motion
                  to: "on"
              action:
                - service: light.turn_on
                  target:
                    entity_id: !input light
        dashboards:
          - url_path: plugin-kitchen
            title: Kitchen
            config:
              views:
                - title: Kitchen
                  cards:
                    - type: entities
                      entities: [switch.fake_plug]
        cards:
          - name: Coffee card
            config: {type: button, entity: switch.fake_plug}
        template_entities:
          - name: Plug watts
            state: "{{ 42 }}"
        virtual_entities:
          - domain: button
            name: Kitchen chime
        sentences:
          - intent: BrewTea
            sentences: ["brew the {name}"]
    """.trimIndent()

    private fun keyPair() = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
    private fun sign(key: java.security.PrivateKey, text: String) = Base64.getEncoder().encodeToString(Signature.getInstance("Ed25519").run { initSign(key); update(text.toByteArray()); sign() })

    @Test
    fun signedPluginInstallsAndUninstallsCleanly() = serverTest { h ->
        val kp = keyPair()
        withUsers { owner, bob ->
            // Unsigned and unknown-key plugins are refused.
            assertEquals("unsigned", owner.cmd("homecore/plugins/install") { put("manifest", pluginYaml); put("accepted_permissions", acceptedJson(pluginYaml)) }.errorCode())
            assertEquals("bad_signature", owner.cmd("homecore/plugins/install") { put("manifest", pluginYaml); put("accepted_permissions", acceptedJson(pluginYaml)); put("signature", sign(kp.private, pluginYaml)) }.errorCode())
            assertTrue(owner.cmd("homecore/plugins/keys/add") { put("name", "example"); put("public_key", Base64.getEncoder().encodeToString(kp.public.encoded)); put("plugin_ids", JsonArray(listOf(JsonPrimitive("kitchen_pack")))) }.success())
            // A tampered manifest no longer matches.
            val tampered = pluginYaml.replace("Kitchen chime", "Kitchen siren")
            assertEquals("bad_signature", owner.cmd("homecore/plugins/install") { put("manifest", tampered); put("accepted_permissions", acceptedJson(tampered)); put("signature", sign(kp.private, pluginYaml)) }.errorCode())

            val r = owner.cmd("homecore/plugins/install") { put("manifest", pluginYaml); put("accepted_permissions", acceptedJson(pluginYaml)); put("signature", sign(kp.private, pluginYaml)) }
            assertTrue(r.success(), r.toString())
            assertEquals("example", r.result().jsonObject.str("signed_by"))
            assertNotNull(h.automation.blueprints.get("plugins/kitchen_pack/motion_light.yaml"))
            assertNotNull(h.dashboardStore.get("plugin-kitchen"))
            assertNotNull(h.entities.states.get("button.kitchen_chime"))
            assertNotNull(h.entities.states.get("sensor.plug_watts"))
            assertTrue(h.automation.assist.settings.value.customSentences.any { "brew the {name}" in it.sentences })
            bob { assertEquals(1, cmd("homecore/plugins/cards").result().jsonObject["cards"]!!.jsonArray.size) }
            assertEquals("off", h.entities.states.get("update.plugin_kitchen_pack")?.state)

            // Disable removes what it created; enable restores it.
            assertTrue(owner.cmd("homecore/plugins/enable") { put("plugin_id", "kitchen_pack"); put("enabled", false) }.success())
            assertNull(h.entities.states.get("button.kitchen_chime"))
            assertTrue(owner.cmd("homecore/plugins/enable") { put("plugin_id", "kitchen_pack"); put("enabled", true) }.success())
            assertNotNull(h.entities.states.get("button.kitchen_chime"))

            // A downgrade is refused.
            val older = pluginYaml.replace("version: 1.0.0", "version: 0.9.0")
            assertEquals("downgrade", owner.cmd("homecore/plugins/install") { put("manifest", older); put("accepted_permissions", acceptedJson(older)); put("signature", sign(kp.private, older)) }.errorCode())

            assertTrue(owner.cmd("homecore/plugins/uninstall") { put("plugin_id", "kitchen_pack") }.success())
            assertNull(h.automation.blueprints.get("plugins/kitchen_pack/motion_light.yaml"))
            assertNull(h.dashboardStore.get("plugin-kitchen"))
            assertNull(h.entities.states.get("button.kitchen_chime"))
            assertNull(h.entities.states.get("sensor.plug_watts"))
            assertNull(h.entities.states.get("update.plugin_kitchen_pack"))
            assertFalse(h.automation.assist.settings.value.customSentences.any { "brew the {name}" in it.sentences })
            assertTrue(owner.cmd("homecore/plugins/list").result().jsonObject["plugins"]!!.jsonArray.isEmpty())
        }
    }

    @Test
    fun pluginPermissionsAreEnforced() = serverTest { _ ->
        withUsers { owner, _ ->
            fun yaml(extra: String) = "id: bad_pack\nname: Bad\nversion: 1.0.0\nauthor: x\ndescription: x\n$extra"
            val cases = mapOf(
                // A section without its permission.
                yaml("permissions: [cards]\nvirtual_entities:\n  - domain: switch\n    name: X") to "invalid_format",
                // Plugins never create locks or alarm panels, nor set codes.
                yaml("permissions: [virtual_entities]\nvirtual_entities:\n  - domain: lock\n    name: X") to "invalid_format",
                // REST only to the hosts it declared, https only.
                yaml("permissions: [\"rest:api.example.org\"]\nrest_sensors:\n  - name: X\n    resource: https://evil.example.com/x") to "invalid_format",
                yaml("permissions: [\"rest:api.example.org\"]\nrest_sensors:\n  - name: X\n    resource: http://api.example.org/x") to "invalid_format",
                // Command line is off unless the operator enabled it.
                yaml("permissions: [command_line]\ncommand_line_sensors:\n  - name: X\n    command: [uptime]") to "not_allowed",
                // Dashboards stay in the plugin- namespace.
                yaml("permissions: [dashboards]\ndashboards:\n  - url_path: lovelace\n    config: {views: []}") to "invalid_format",
                // Unknown keys (e.g. code) are refused.
                yaml("permissions: []\njar: plugin.jar") to "invalid_format",
            )
            for ((text, code) in cases) {
                assertEquals(code, owner.cmd("homecore/plugins/install") { put("manifest", text); put("accepted_permissions", acceptedJson(text)); put("allow_unsigned", true) }.errorCode(), text)
            }
            // The catalog is off by default.
            assertEquals("not_configured", owner.cmd("homecore/plugins/catalog/refresh").errorCode())
            assertEquals("invalid_format", owner.cmd("homecore/plugins/catalog/set") { put("url", "http://plain.example.org/index.json") }.errorCode())
        }
    }

    @Test
    fun suggestionsAndRepairsAnswer() = serverTest { _ ->
        withUsers { owner, _ ->
            val r = owner.cmd("homecore/suggestions/list")
            assertTrue(r.success(), r.toString())
            assertTrue(r.result().jsonObject["suggestions"] is JsonArray)
            assertTrue(owner.cmd("homecore/suggestions/dismiss") { put("suggestion_id", "x") }.success())
            assertEquals("not_supported", owner.cmd("repairs/fix") { put("issue_id", "no_recent_backup") }.errorCode())
            assertEquals("not_found", owner.cmd("repairs/fix") { put("issue_id", "integration_failed:nope") }.errorCode())
        }
    }
}

/** A Wyoming service on localhost answering `transcribe` with [transcript] and `synthesize` with [SPEECH]. */
private class FakeWyoming(private val transcript: String) : AutoCloseable {
    private val server = ServerSocket(0, 10, InetAddress.getLoopbackAddress())
    val port: Int = server.localPort
    @Volatile var audioReceived = 0
    @Volatile var lastVoice: String? = null

    private val acceptor = thread(isDaemon = true) {
        while (!server.isClosed) {
            val s = runCatching { server.accept() }.getOrNull() ?: break
            thread(isDaemon = true) { s.use { serve(it.getInputStream(), it.getOutputStream()) } }
        }
    }

    private fun serve(input: InputStream, output: java.io.OutputStream) = runBlocking {
        val src = object : WyomingSource {
            override suspend fun readByte(): Int = input.read()
            override suspend fun readFully(n: Int): ByteArray = input.readNBytes(n).also { require(it.size == n) }
        }
        fun send(e: WyomingEvent) { output.write(WyomingCodec.encode(e)); output.flush() }
        var audio = 0
        while (true) {
            val ev = WyomingCodec.decode(src) ?: break
            when (ev.type) {
                "audio-chunk" -> audio += ev.payload?.size ?: 0
                "audio-stop" -> { audioReceived = audio; send(WyomingEvent("transcript", buildJsonObject { put("text", transcript) })) }
                "synthesize" -> {
                    lastVoice = (ev.data["voice"] as? JsonObject)?.get("name")?.jsonPrimitive?.content
                    val fmt = buildJsonObject { put("rate", 22050); put("width", 2); put("channels", 1) }
                    send(WyomingEvent("audio-start", fmt))
                    send(WyomingEvent("audio-chunk", fmt, SPEECH.copyOfRange(0, 500)))
                    send(WyomingEvent("audio-chunk", fmt, SPEECH.copyOfRange(500, SPEECH.size)))
                    send(WyomingEvent("audio-stop"))
                }
            }
        }
    }

    override fun close() { server.close(); acceptor.join(1000) }

    companion object { val SPEECH = ByteArray(1200) { (it % 251).toByte() } }
}

/** The permissions a manifest text asks for, as the admin approves them. */
private fun acceptedJson(text: String): JsonArray = JsonArray(
    Regex("permissions: \\[(.*?)]").find(text)!!.groupValues[1].split(',')
        .map { it.trim().trim('"') }.filter { it.isNotEmpty() }.map { JsonPrimitive(it) },
)
