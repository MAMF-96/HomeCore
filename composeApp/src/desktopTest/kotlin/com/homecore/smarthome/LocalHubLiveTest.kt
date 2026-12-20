package com.homecore.smarthome

import com.homecore.smarthome.debug.DebugLogger
import com.homecore.smarthome.integration.LanScanner
import com.homecore.smarthome.integration.camera.CameraHttpException
import com.homecore.smarthome.integration.camera.discoverOnvifCameras
import com.homecore.smarthome.integration.camera.fetchSnapshot
import com.homecore.smarthome.integration.camera.isJpeg
import com.homecore.smarthome.integration.camera.mjpegFrames
import com.homecore.smarthome.model.AutomationAction
import com.homecore.smarthome.model.CameraProtocol
import com.homecore.smarthome.model.CameraAction
import com.homecore.smarthome.integration.camera.v720.V720Streams
import com.homecore.smarthome.integration.camera.v720.V720Messages
import com.homecore.smarthome.integration.camera.v720.V720StreamDecoder
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import com.homecore.smarthome.integration.camera.v720.V720SdTransfer
import com.homecore.smarthome.media.saveVideoBytes
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.assertContentEquals
import kotlinx.coroutines.async
import kotlinx.coroutines.isActive
import kotlinx.coroutines.coroutineScope
import kotlin.test.assertNotNull
import com.homecore.smarthome.model.CameraStreamKind
import com.homecore.smarthome.model.AutomationRule
import com.homecore.smarthome.model.AutomationTrigger
import com.homecore.smarthome.model.DeviceCommand
import com.homecore.smarthome.model.DeviceType
import com.homecore.smarthome.model.DiscoveredDevice
import com.homecore.smarthome.model.Protocol
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import com.homecore.smarthome.model.IntegrationConfig
import com.homecore.smarthome.model.IntegrationHealth
import com.homecore.smarthome.model.IntegrationKind
import com.homecore.smarthome.model.RoomId
import com.homecore.smarthome.model.SmartDevice
import com.homecore.smarthome.model.SmartScene
import com.homecore.smarthome.repository.LocalHubRepository
import com.homecore.smarthome.storage.SettingsPreferencesStorage
import com.russhwolf.settings.PreferencesSettings
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import com.homecore.smarthome.integration.camera.pv.NvtEventType
import io.ktor.client.plugins.HttpTimeout
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * End-to-end against a real Mosquitto broker plus simulated Zigbee2MQTT / Tasmota / Shelly / ESPHome devices.
 * Run with LOCAL_HUB_LIVE=1 (see scripts in the PR description); skipped otherwise.
 */
class LocalHubLiveTest {
    /** Same hub on the entity layer (M0.2): devices are projected from entities, commands go through services. */
    @Test
    fun localHubOnEntityLayer() {
        if (System.getenv("LOCAL_HUB_LIVE") != "1") return
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val http = HttpClient(CIO) { expectSuccess = false; install(HttpTimeout) { requestTimeoutMillis = 6_000 } }
            val prefs = java.util.prefs.Preferences.userRoot().node("homecore-livetest-entity-${System.nanoTime()}")
            try {
                val notifications = java.util.concurrent.CopyOnWriteArrayList<String>()
                val hub = LocalHubRepository(scope, DebugLogger(), SettingsPreferencesStorage(PreferencesSettings(prefs)), http, useEntityLayer = true) { notifications += it }
                val rt = assertNotNull(hub.entityRuntime)
                hub.connect()
                hub.addIntegration(IntegrationConfig("", IntegrationKind.MQTT, "Broker", "127.0.0.1"))
                hub.addIntegration(IntegrationConfig("", IntegrationKind.SHELLY, "Shelly", "127.0.0.1", port = 8081))
                val bulb = withTimeout(15_000) { hub.devices.first { l -> l.any { it.name == "Kitchen Bulb" && it.isOnline } } }.first { it.name == "Kitchen Bulb" }
                assertEquals(DeviceType.LIGHT, bulb.type)
                withTimeout(15_000) { hub.entities.first { "light.kitchen_bulb" in it && it.keys.any { k -> k.startsWith("sensor.hall_sensor_") } } }
                println("✓ entities: ${hub.entities.value.keys.sorted()}")

                hub.sendCommand(DeviceCommand(bulb.id, isOn = true, brightness = 40)).getOrThrow()
                withTimeout(15_000) {
                    hub.entities.first { m -> m["light.kitchen_bulb"]?.let { it.state == "on" && it.attributes["brightness"]?.jsonPrimitive?.int == 102 } == true }
                }
                withTimeout(15_000) { hub.devices.first { l -> l.any { it.id == bulb.id && it.isOn && it.brightness == 40 } } }
                println("✓ light.turn_on via services → bulb 40 % (102/255)")

                rt.services.call("light", "turn_off", buildJsonObject { put("entity_id", "light.kitchen_bulb") }).getOrThrow()
                withTimeout(15_000) { hub.entities.first { it["light.kitchen_bulb"]?.state == "off" } }
                println("✓ light.turn_off service call")

                // Phase 1: a YAML automation and a migrated app rule both run on the automation engine.
                val sys = assertNotNull(hub.automationSystem)
                sys.automations.save("dim_on_event", com.homecore.smarthome.yaml.Yaml.parse(
                    """
                    alias: Bulb on at 60 %
                    triggers: [{trigger: event, event_type: live_test_go}]
                    actions:
                      - action: light.turn_on
                        target: {entity_id: light.kitchen_bulb}
                        data: {brightness_pct: 60}
                    """.trimIndent()
                ) as kotlinx.serialization.json.JsonObject)
                hub.saveAutomation(AutomationRule(
                    id = "live_rule", name = "Bulb off → notify",
                    triggers = listOf(AutomationTrigger.State(bulb.id, on = false)),
                    actions = listOf(AutomationAction.Notify("bulb went off")),
                )).getOrThrow()
                withTimeout(5_000) { sys.automations.instances.first { "legacy_live_rule" in it && "dim_on_event" in it } }
                withTimeout(5_000) { hub.automations.first { l -> l.any { it.id == "dim_on_event" && it.readOnlyReason != null } } }
                rt.bus.fire("live_test_go")
                withTimeout(15_000) {
                    hub.entities.first { m -> m["light.kitchen_bulb"]?.let { it.state == "on" && it.attributes["brightness"]?.jsonPrimitive?.int == 153 } == true }
                }
                println("✓ YAML automation: event → light.turn_on 60 % (153/255)")
                rt.services.call("light", "turn_off", buildJsonObject { put("entity_id", "light.kitchen_bulb") }).getOrThrow()
                withTimeout(15_000) { while ("bulb went off" !in notifications) kotlinx.coroutines.delay(50) }
                withTimeout(5_000) { hub.automations.first { l -> l.any { it.id == "live_rule" && it.lastTriggeredMillis != null } } }
                println("✓ migrated app rule fired on the new engine (notify)")

                hub.disconnect()
                withTimeout(5_000) { hub.entities.first { it.isEmpty() } }
                assertTrue(rt.registries.entity("light.kitchen_bulb") != null, "registry keeps the entity")
            } finally {
                scope.cancel(); http.close(); prefs.removeNode()
            }
        }
    }

    @Test
    fun localHubDrivesRealProtocols() {
        if (System.getenv("LOCAL_HUB_LIVE") != "1") return
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val http = HttpClient(CIO) { expectSuccess = false; install(HttpTimeout) { requestTimeoutMillis = 6_000 } }
            val prefs = java.util.prefs.Preferences.userRoot().node("homecore-livetest-${System.nanoTime()}")
            try {
            val settings = PreferencesSettings(prefs)
            val hub = LocalHubRepository(scope, DebugLogger(), SettingsPreferencesStorage(settings), http) { println("NOTIFY $it") }
            hub.connect()
            hub.addIntegration(IntegrationConfig("", IntegrationKind.MQTT, "Broker", "127.0.0.1"))
            hub.addIntegration(IntegrationConfig("", IntegrationKind.SHELLY, "Shelly", "127.0.0.1", port = 8081))
            hub.addIntegration(IntegrationConfig("", IntegrationKind.TASMOTA, "Tasmota", "127.0.0.1", port = 8082))
            hub.addIntegration(IntegrationConfig("", IntegrationKind.ESPHOME, "ESPHome", "127.0.0.1", port = 8083))
            // IP camera: AUTO (ONVIF + MJPEG probe → MJPEG wins) and strict ONVIF (→ RTSP from GetStreamUri, digest-authenticated).
            hub.addIntegration(IntegrationConfig("", IntegrationKind.CAMERA, "Porch Cam", "127.0.0.1", port = 8084, username = "admin", password = "cam123"))
            hub.addIntegration(IntegrationConfig("", IntegrationKind.CAMERA, "Garden Cam", "127.0.0.1", port = 8084, username = "admin", password = "cam123",
                cameraProtocol = CameraProtocol.ONVIF))

            suspend fun waitFor(label: String, pred: (List<SmartDevice>) -> Boolean): List<SmartDevice> =
                kotlinx.coroutines.withTimeoutOrNull(15_000) { hub.devices.first { pred(it) } }?.also { println("✓ $label") } ?: run {
                    println("✗ $label"); hub.devices.value.forEach { println("   have ${it.type} '${it.name}' on=${it.isOn} b=${it.brightness} w=${it.powerWatts} online=${it.isOnline}") }
                    hub.integrations.value.forEach { println("   int ${it.config.kind} ${it.health} ${it.deviceCount}") }
                    error("timeout: $label")
                }
            fun List<SmartDevice>.named(n: String) = first { it.name == n }

            val all = waitFor("all 8 devices discovered") { l ->
                listOf("Kitchen Bulb", "Hall Sensor", "Desk Plug Relay", "Fan Socket", "Garage Light", "Porch Dimmer", "Bedside Lamp", "Bedroom Node")
                    .all { n -> l.any { it.name == n } } &&
                    listOf("Hall Sensor", "Bedroom Node", "Garage Door sensor").all { n -> l.any { it.name == n && it.temperatureC != null } }
            }
            all.forEach { println("  ${it.type} ${it.name} on=${it.isOn} ${it.brightness ?: ""} ${it.temperatureC ?: ""}") }

            // Cameras.
            val cams = waitFor("both cameras online") { l -> l.count { it.type == DeviceType.CAMERA && it.isOnline } == 2 }
            val porch = cams.named("Porch Cam")
            val garden = cams.named("Garden Cam")
            println("  porch ${porch.streamKind} ${porch.streamUrl} snap=${porch.snapshotUrl} audio=${porch.hasAudio}")
            println("  garden ${garden.streamKind} ${garden.streamUrl} snap=${garden.snapshotUrl} audio=${garden.hasAudio}")
            assertEquals(CameraStreamKind.MJPEG, porch.streamKind)
            assertEquals("http://admin:cam123@127.0.0.1:8084/video", porch.streamUrl)
            assertEquals("http://admin:cam123@127.0.0.1:8084/snapshot.jpg", porch.snapshotUrl)
            assertEquals(CameraStreamKind.RTSP, garden.streamKind)
            assertEquals("rtsp://admin:cam123@127.0.0.1:8554/live?profile=main&x=1", garden.streamUrl)
            assertEquals("http://admin:cam123@127.0.0.1:8084/snapshot.jpg", garden.snapshotUrl)
            assertEquals(true, garden.hasAudio)
            assertTrue(hub.sendCommand(DeviceCommand(porch.id, isOn = false)).isFailure, "cameras are read-only")
            val frames = withTimeout(10_000) { mjpegFrames(http, porch.streamUrl!!).take(3).toList() }
            assertTrue(frames.size >= 2 && frames.all { isJpeg(it) && it.size > 100 }, "MJPEG frames")
            assertTrue(frames.map { it.contentHashCode() }.distinct().size >= 2, "frames change")
            println("✓ MJPEG ${frames.map { it.size }} bytes")
            // HTTP Digest (RFC 2617): the sim rejects Basic on /digest/*, so this proves the 401 → Digest retry.
            val digestUrl = "http://admin:cam123@127.0.0.1:8084/digest/snapshot.jpg"
            val digestSnap = fetchSnapshot(http, digestUrl)
            assertTrue(isJpeg(digestSnap) && digestSnap.size > 100, "Digest snapshot")
            val badDigest = runCatching { fetchSnapshot(http, "http://admin:nope@127.0.0.1:8084/digest/snapshot.jpg") }.exceptionOrNull()
            assertTrue(badDigest is CameraHttpException && badDigest.message!!.contains("password"), "wrong Digest password → $badDigest")
            val digestFrames = withTimeout(10_000) { mjpegFrames(http, "http://admin:cam123@127.0.0.1:8084/digest/video").take(2).toList() }
            assertTrue(digestFrames.size == 2 && digestFrames.all { isJpeg(it) }, "Digest MJPEG frames")
            // Credentials are withheld from a URL whose host is not the camera's, and redirects are not followed.
            val foreign = runCatching { fetchSnapshot(http, digestUrl, credentialHost = "192.0.2.1") }.exceptionOrNull()
            assertTrue(foreign is CameraHttpException, "creds not sent to a foreign host → $foreign")
            assertTrue(runCatching { fetchSnapshot(http, "http://127.0.0.1:8084/redirect/snapshot.jpg") }.isFailure, "redirect not followed")
            println("✓ Digest snapshot ${digestSnap.size} bytes + MJPEG, creds scoped, no redirects")
            val bad = hub.addIntegration(IntegrationConfig("", IntegrationKind.CAMERA, "Bad Cam", "127.0.0.1", port = 8084, username = "admin", password = "nope",
                cameraProtocol = CameraProtocol.ONVIF))
            val badHealth = withTimeout(15_000) { hub.integrations.first { l -> l.any { it.config.id == bad.id && it.health is IntegrationHealth.Failed } } }
                .first { it.config.id == bad.id }.health
            println("  wrong password → $badHealth")
            assertTrue((badHealth as IntegrationHealth.Failed).message.contains("password", ignoreCase = true))
            hub.removeIntegration(bad.id)
            withTimeout(5_000) { hub.integrations.first { l -> l.none { it.config.id == bad.id } } }

            // ONVIF WS-Discovery (UDP multicast) → Devices-tab scan → one-tap pair creates a CAMERA integration.
            val probe = discoverOnvifCameras(2_000)
            println("  WS-Discovery: $probe")
            assertTrue(probe.any { it.host == "127.0.0.1" && it.port == 8084 && it.path == "/onvif/device_service" && it.name == "Sim Camera" }, "WS-Discovery found the sim camera")
            val found = withTimeout(10_000) { LanScanner(http).scan(emptyList()).first { it.address == "camera://127.0.0.1:8084" } }
            assertEquals(DeviceType.CAMERA, found.type)
            val paired = hub.pair(found, RoomId.LIVING_ROOM).getOrThrow()
            println("✓ paired '${paired.name}' ${paired.streamKind} ${paired.streamUrl}")
            assertEquals(DeviceType.CAMERA, paired.type)
            assertEquals(CameraStreamKind.MJPEG, paired.streamKind) // no credentials: ONVIF refused, open MJPEG still works

            // Naxclow V720 camera (AP mode) on the sim's 127.0.0.1:6123: raw-TCP handshake, JPEG reassembly, A-law audio, IR.
            hub.addIntegration(IntegrationConfig("", IntegrationKind.V720, "Nax Cam", "127.0.0.1", port = 6123, v720DeviceId = "Nax_ 22000c013f96"))
            val nax = waitFor("V720 camera online with base info") { l -> l.any { it.name == "Nax Cam" && it.isOnline && it.firmwareVersion != null } }.named("Nax Cam")
            assertEquals(CameraStreamKind.V720, nax.streamKind)
            assertEquals("202212011602", nax.firmwareVersion)
            assertEquals(88, nax.batteryPercent)
            assertTrue(nax.streamUrl!!.endsWith("/22000C013F96"), nax.streamUrl)
            val v720 = assertNotNull(V720Streams.get(nax.id))
            val (v720Frames, v720Audio) = withTimeout(10_000) {
                coroutineScope {
                    val audio = async { v720.audio.take(2).toList() }
                    v720.frames.take(3).toList() to audio.await()
                }
            }
            assertTrue(v720Frames.size >= 2 && v720Frames.all { isJpeg(it) && it.size > 100 }, "V720 JPEG frames")
            assertTrue(v720Frames.all { javax.imageio.ImageIO.read(java.io.ByteArrayInputStream(it)) != null }, "V720 frames decode")
            assertTrue(v720Frames.map { it.contentHashCode() }.distinct().size >= 2, "V720 frames change")
            assertTrue(v720Audio.size == 2 && v720Audio.all { pcm -> pcm.size == 800 && pcm.any { it > 1000 } && pcm.any { it < -1000 } }, "V720 A-law tone decoded")
            println("✓ V720 ${v720Frames.map { it.size }} JPEG bytes + ${v720Audio.size}×${v720Audio.first().size} PCM samples")
            hub.sendCommand(DeviceCommand(nax.id, cameraAction = CameraAction.IR_ON)).getOrThrow()
            waitFor("V720 IR on") { l -> l.named("Nax Cam").irLedOn == true }
            // V720 SD card over the same session: 400 dates → 402 + cmd-8 XML catalogue → 404 size → 406 + cmd-7 chunks → 408.
            assertEquals(true, v720.sdState.value.present, "base info sdDevStatus")
            val sdFiles = withTimeout(15_000) { v720.listSdFiles() }
            println("✓ V720 SD: ${sdFiles.map { it.path }}")
            assertEquals(listOf("/20260105/16/38.avi", "/20260105/16/37.avi", "/20260105/16/36.avi", "/20260104/09/00.avi"), sdFiles.map { it.path })
            val sdDone = withTimeout(20_000) { v720.downloadSdFile(sdFiles.first()).toList().last() } as V720SdTransfer.Done
            val avi = sdDone.readBytes().also { sdDone.temp.delete() }
            assertEquals(sdDone.file.size, avi.size.toLong(), "downloaded the announced size")
            assertTrue(avi.size > 4096 * 2, "spans several 4096-byte chunks")
            assertEquals("RIFF", avi.copyOfRange(0, 4).decodeToString()); assertEquals("AVI ", avi.copyOfRange(8, 12).decodeToString())
            fun le(o: Int) = (avi[o].toInt() and 0xFF) or ((avi[o + 1].toInt() and 0xFF) shl 8) or ((avi[o + 2].toInt() and 0xFF) shl 16) or ((avi[o + 3].toInt() and 0xFF) shl 24)
            assertEquals(avi.size - 8, le(4))
            val sdFrames = mutableListOf<ByteArray>()
            run {
                var i = 12
                while (i + 8 <= avi.size) {
                    val id = avi.copyOfRange(i, i + 4).decodeToString(); val n = le(i + 4)
                    when (id) { "LIST" -> { i += 12; continue }; "00dc" -> sdFrames += avi.copyOfRange(i + 8, i + 8 + n) }
                    i += 8 + n + (n and 1)
                }
            }
            assertEquals(60, sdFrames.size, "AVI movi frames")
            assertTrue(sdFrames.all { javax.imageio.ImageIO.read(java.io.ByteArrayInputStream(it)) != null }, "SD AVI frames decode")
            val mediaDir = java.nio.file.Files.createTempDirectory("homecore-media").toFile()
            System.setProperty("homecore.media.dir", mediaDir.absolutePath)
            val savedSd = com.homecore.smarthome.media.MediaSaver.saveVideoBytes("sd_${sdDone.file.name}.avi", avi)
            assertContentEquals(avi, java.io.File(savedSd.ref).readBytes())
            println("✓ V720 SD download ${avi.size} B → ${savedSd.location}")
            // Live view resumes after the SD session (the integration re-sends start while someone watches).
            val after = withTimeout(10_000) { v720.frames.drop(1).first() }
            assertTrue(isJpeg(after), "V720 live resumed after SD")
            // Record ~1 s of live V720 frames + audio into an AVI the way the app's Record button does.
            val rec = com.homecore.smarthome.media.AviMjpegWriter(com.homecore.smarthome.media.MemoryAppendStore(), withAudio = true)
            withTimeoutOrNull(1_500) {
                coroutineScope {
                    launch { v720.audio.collect { rec.addAudio(it) } }
                    v720.frames.collect { rec.addVideoFrame(it, System.currentTimeMillis()) }
                }
            }
            val recBytes = java.io.ByteArrayOutputStream().also { os -> rec.finish { b, o, n -> os.write(b, o, n) } }.toByteArray()
            val savedRec = com.homecore.smarthome.media.MediaSaver.saveVideoBytes("rec.avi", recBytes)
            assertTrue(rec.videoFrames >= 5 && rec.fps in 3.0..30.0, "recorded ${rec.videoFrames} frames @ ${rec.fps}")
            println("✓ V720 recording ${rec.videoFrames} frames @ ${(rec.fps * 10).toInt() / 10.0} fps, ${recBytes.size} B → ${savedRec.location}")
            // V720 talk-back + AP-mode features against the simulator: fake mic -> chunker -> A-law -> cmd 4 frames, settings, PTZ, Wi-Fi scan.
            coroutineScope {
                val viewer = launch { v720.frames.collect { } } // keeps the camera streaming (G-sensor samples ride on live)
                assertEquals(com.homecore.smarthome.integration.camera.v720.V720Accel(120, -240, 16384), withTimeout(5_000) { v720.accel.first { it != null } }, "G-sensor cmd 10")
                val micReads = intArrayOf(0)
                val fakeMic = object : com.homecore.smarthome.ui.camera.MicCapture {
                    override fun read(buf: ByteArray, off: Int, len: Int): Int {
                        val n = minOf(len, 300) // odd-sized reads: the chunker must still emit exact 1280-byte chunks
                        for (i in 0 until n) buf[off + i] = if ((micReads[0] + i) % 2 == 0) (micReads[0] + i).toByte() else 0x10
                        micReads[0] += n; return n
                    }
                    override fun close() = Unit
                }
                val before = simV720Stats()["talk"]!!.jsonObject["frames"]!!.jsonPrimitive.int
                var sent = 0
                com.homecore.smarthome.ui.camera.micChunks { fakeMic }.take(6).collect { pcm ->
                    assertEquals(1280, pcm.size)
                    v720.sendTalkFrame(com.homecore.smarthome.integration.camera.v720.ALaw.encodePcm16le(pcm)); sent++
                }
                var talk = simV720Stats()["talk"]!!.jsonObject
                withTimeout(3_000) { while (talk["frames"]!!.jsonPrimitive.int < before + 6) { kotlinx.coroutines.delay(50); talk = simV720Stats()["talk"]!!.jsonObject } }
                assertEquals(0, talk["bad"]!!.jsonPrimitive.int, "sim saw a talk frame with a wrong header: ${talk["last"]}")
                assertEquals(talk["frames"]!!.jsonPrimitive.int * 640, talk["bytes"]!!.jsonPrimitive.int, "640 A-law bytes per frame")
                println("✓ V720 talk-back: $sent frames reached the sim (640 B, cmd 4, forwardId \"00000000\"): ${talk["last"]!!.jsonPrimitive.content}")

                // Motion detection: sent as 502/205, reflected in base info (camera's own answer), and back off again.
                v720.command(com.homecore.smarthome.integration.camera.v720.V720Commands.motionDetection(true))
                withTimeout(5_000) { v720.info.first { it.flag("moveAlert") == true } }
                kotlinx.coroutines.delay(600) // the base-info refresh the command triggers must agree, not flip it back
                assertEquals(true, v720.info.value.flag("moveAlert"), "camera confirmed moveAlert=1")
                v720.command(com.homecore.smarthome.integration.camera.v720.V720Commands.motionSensitivity(3))
                withTimeout(5_000) { v720.info.first { it.int("moveGrade") == 3 } }
                v720.command(com.homecore.smarthome.integration.camera.v720.V720Commands.motionDetection(false))
                withTimeout(5_000) { v720.info.first { it.flag("moveAlert") == false } }
                assertTrue(v720.info.value.hasPtz, "motorStatus from base info")
                // PTZ press/release reaches the sim.
                v720.command(com.homecore.smarthome.integration.camera.v720.V720Commands.ptz(com.homecore.smarthome.integration.camera.v720.V720Commands.PTZ_UP))
                v720.command(com.homecore.smarthome.integration.camera.v720.V720Commands.ptz(com.homecore.smarthome.integration.camera.v720.V720Commands.PTZ_STOP))
                val seen = withTimeout(5_000) {
                    var l = simV720Stats()["seen"]!!.jsonArray.map { it.jsonObject }
                    while (l.count { it["code"]?.jsonPrimitive?.int == 212 } < 2) { kotlinx.coroutines.delay(50); l = simV720Stats()["seen"]!!.jsonArray.map { it.jsonObject } }
                    l
                }
                assertEquals(listOf(3, 0), seen.filter { it["code"]?.jsonPrimitive?.int == 212 }.takeLast(2).map { it["motorState"]!!.jsonPrimitive.int }, "PTZ up then stop")
                assertTrue(seen.any { it["code"]?.jsonPrimitive?.int == 205 && it["moveAlert"]?.jsonPrimitive?.int == 1 }, "sim got moveAlert=1")
                // Wi-Fi scan decodes scanWifiBase64.
                assertEquals(
                    listOf(com.homecore.smarthome.integration.camera.v720.V720WifiNetwork("HomeNet", -40), com.homecore.smarthome.integration.camera.v720.V720WifiNetwork("Cafe Free", -70), com.homecore.smarthome.integration.camera.v720.V720WifiNetwork("Guest 5G", -85)),
                    v720.scanWifi(),
                )
                // Video-only live keeps frames flowing; back to audio+video.
                v720.setLiveMode(com.homecore.smarthome.integration.camera.v720.V720LiveMode.VIDEO_ONLY)
                assertTrue(isJpeg(withTimeout(5_000) { v720.frames.drop(1).first() }), "video-only live")
                v720.setLiveMode(com.homecore.smarthome.integration.camera.v720.V720LiveMode.AUDIO_VIDEO)
                assertEquals(800, withTimeout(5_000) { v720.audio.first().size }, "audio resumes")
                viewer.cancel()
                println("✓ V720 features: motion toggle reflected in base info, PTZ 3→0, Wi-Fi scan 3 networks, live modes")
            }
            mediaDir.deleteRecursively()
            assertTrue(hub.integrations.value.all { it.health == IntegrationHealth.Online }, hub.integrations.value.joinToString { "${it.config.name}=${it.health}" })
            assertEquals(DeviceType.LIGHT, all.named("Kitchen Bulb").type)
            assertEquals(22.5, all.named("Hall Sensor").temperatureC)
            assertEquals(23.4, all.named("Bedroom Node").temperatureC)
            assertEquals(31.2, all.named("Garage Door sensor").temperatureC)

            // Zigbee2MQTT light: brightness round-trip through the bridge.
            hub.sendCommand(DeviceCommand(all.named("Kitchen Bulb").id, isOn = true, brightness = 50)).getOrThrow()
            waitFor("Z2M bulb 50%") { l -> l.named("Kitchen Bulb").let { it.isOn && it.brightness == 50 } }
            // HA-discovery switch + sibling power sensor.
            hub.sendCommand(DeviceCommand(all.named("Desk Plug Relay").id, isOn = true)).getOrThrow()
            waitFor("HA-discovery plug on, 61.5 W") { l -> l.named("Desk Plug Relay").let { it.isOn && it.powerWatts == 61.5 } }
            // Tasmota native MQTT.
            hub.sendCommand(DeviceCommand(all.named("Fan Socket").id, isOn = true)).getOrThrow()
            waitFor("Tasmota MQTT on") { l -> l.named("Fan Socket").isOn }
            // Shelly Gen2 HTTP RPC.
            hub.sendCommand(DeviceCommand(all.named("Garage Light").id, isOn = true)).getOrThrow()
            waitFor("Shelly on, 12 W") { l -> l.named("Garage Light").let { it.isOn && it.powerWatts == 12.0 } }
            // Tasmota HTTP dimmer.
            hub.sendCommand(DeviceCommand(all.named("Porch Dimmer").id, brightness = 70)).getOrThrow()
            waitFor("Tasmota dimmer 70%") { l -> l.named("Porch Dimmer").let { it.isOn && it.brightness == 70 } }
            // ESPHome SSE light.
            hub.sendCommand(DeviceCommand(all.named("Bedside Lamp").id, isOn = true, brightness = 80)).getOrThrow()
            waitFor("ESPHome lamp 80%") { l -> l.named("Bedside Lamp").let { it.isOn && it.brightness in 79..80 } }

            // Rooms / renames persist across restarts.
            hub.updateDevice(all.named("Kitchen Bulb").id, "Pendant", RoomId.KITCHEN).getOrThrow()
            waitFor("rename + room") { l -> l.any { it.name == "Pendant" && it.room == RoomId.KITCHEN } }

            // Local scenes + automations run without any server.
            val ids = hub.devices.value.associate { it.name to it.id }
            hub.saveScene(SmartScene("s1", "All off", "إطفاء", "away", listOf(
                DeviceCommand(ids.getValue("Pendant"), isOn = false), DeviceCommand(ids.getValue("Garage Light"), isOn = false),
            ))).getOrThrow()
            hub.runScene("s1").getOrThrow()
            waitFor("scene turned 2 devices off") { l -> !l.named("Pendant").isOn && !l.named("Garage Light").isOn }

            hub.saveAutomation(AutomationRule(
                id = "a1", name = "Plug follows fan",
                triggers = listOf(AutomationTrigger.State(ids.getValue("Fan Socket"), on = false)),
                conditions = emptyList(),
                actions = listOf(AutomationAction.Device(DeviceCommand(ids.getValue("Desk Plug Relay"), isOn = false))),
            )).getOrThrow()
            hub.sendCommand(DeviceCommand(ids.getValue("Fan Socket"), isOn = false)).getOrThrow()
            waitFor("automation fired on state change") { l -> !l.named("Desk Plug Relay").isOn }

            // Empty retained discovery config = device removed (exact entity only).
            val cfgTopic = "homeassistant/switch/esp_plug/relay/config"
            val original = ProcessBuilder("mosquitto_sub", "-t", cfgTopic, "-C", "1", "-W", "3").start().inputStream.bufferedReader().readText().trim()
            ProcessBuilder("mosquitto_pub", "-r", "-t", cfgTopic, "-n").start().waitFor()
            waitFor("HA-discovery removal drops the plug") { l -> l.none { it.name == "Desk Plug Relay" } && l.any { it.name == "Fan Socket" } }
            ProcessBuilder("mosquitto_pub", "-r", "-t", cfgTopic, "-m", original).start().waitFor()
            waitFor("re-announce brings it back") { l -> l.any { it.name == "Desk Plug Relay" } }

            println("ping ${hub.ping().getOrThrow()} ms")
            hub.disconnect()

            // Restart from persisted state.
            val hub2 = LocalHubRepository(scope, DebugLogger(), SettingsPreferencesStorage(settings), http) {}
            hub2.connect()
            withTimeout(15_000) { hub2.devices.first { l -> l.any { it.name == "Pendant" && it.room == RoomId.KITCHEN } } }
            assertEquals(8, hub2.integrations.value.size)
            assertEquals(1, hub2.scenes.value.size)
            assertEquals(1, hub2.automations.value.size)
            println("✓ state restored after restart")
            hub2.disconnect()
            scope.cancel()
            } finally {
                // Never leave the temp java prefs node behind.
                runCatching { prefs.removeNode(); prefs.flush() }
            }
        }
    }

    /** Auto-discovery against the simulator: ONVIF WS-Discovery camera on :8084 + V720 sim on :6123, both on loopback. */
    @Test
    fun cameraAutoScanFindsSimulatedCamerasAndSkipsAddedOnes() {
        if (System.getenv("LOCAL_HUB_LIVE") != "1") return
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val http = HttpClient(CIO) { expectSuccess = false; install(HttpTimeout) { requestTimeoutMillis = 6_000 } }
            val prefs = java.util.prefs.Preferences.userRoot().node("homecore-livetest-scan-${System.nanoTime()}")
            try {
                val storage = SettingsPreferencesStorage(PreferencesSettings(prefs))
                val hub = LocalHubRepository(scope, DebugLogger(), storage, http) { }
                hub.connect()
                val sent = mutableListOf<Pair<String, String>>()
                val notifier = object : com.homecore.smarthome.platform.SystemNotifier {
                    override fun notify(title: String, body: String) { sent += title to body }
                    override fun requestPermission() = Unit
                }
                val ints = hub.integrations.map { l -> l.map { it.config } }.stateIn(scope, kotlinx.coroutines.flow.SharingStarted.Eagerly, emptyList())
                val detector = com.homecore.smarthome.discovery.LanCameraDetector(
                    http,
                    com.homecore.smarthome.discovery.CameraProbeOptions(
                        scanSubnets = false, extraHosts = listOf("127.0.0.1"), httpPorts = listOf(8084), v720Gateway = null, onvifTimeoutMs = 2_000,
                    ),
                    localIp = { null },
                )
                val scanner = com.homecore.smarthome.discovery.CameraAutoScanner(scope, com.homecore.smarthome.discovery.CameraDiscoveryStore(storage), ints, detector, notifier)

                val first = scanner.scanNow()
                println("scan 1: " + first.joinToString { "${it.id} ${it.kind} :${it.port} [${it.detail}]" })
                val cam = first.first { !it.isV720 }
                val nax = first.first { it.isV720 }
                assertEquals("camera://127.0.0.1", cam.id)
                assertEquals(com.homecore.smarthome.discovery.FoundCameraKind.ONVIF, cam.kind)
                assertEquals(8084, cam.port)
                assertTrue(cam.detail.contains("MJPEG"), "HTTP probe agrees with WS-Discovery: ${cam.detail}")
                assertEquals("v720://127.0.0.1", nax.id)
                assertEquals(6123, nax.port)
                assertTrue(nax.label.startsWith("Nax_"), nax.label)
                assertEquals(1, sent.size, "one notification for the first sighting")

                // Adding the V720 camera removes it from the offer; the ONVIF one stays.
                hub.addIntegration(IntegrationConfig("", IntegrationKind.V720, "Nax Cam", "127.0.0.1", port = 6123))
                withTimeout(5_000) { ints.first { l -> l.any { it.kind == IntegrationKind.V720 } } }
                assertEquals(listOf("camera://127.0.0.1"), scanner.scanNow().map { it.id })
                assertEquals(1, sent.size, "no new notification for already-announced cameras")

                // "Add" path: pair through the same address the card uses; then nothing is left to offer.
                val paired = hub.pair(DiscoveredDevice("c", "ONVIF · ${cam.label}", DeviceType.CAMERA, Protocol.WIFI, cam.pairAddress, -50), RoomId.ALL).getOrThrow()
                assertEquals(DeviceType.CAMERA, paired.type)
                withTimeout(5_000) { ints.first { l -> l.any { it.kind == IntegrationKind.CAMERA } } }
                assertEquals(emptyList(), scanner.scanNow())
                assertEquals(emptyList(), scanner.found.first { true })
                println("✓ camera auto-scan: found ONVIF+V720 sims, excluded added ones, 1 notification")
                hub.disconnect()
            } finally {
                scope.cancel()
                runCatching { prefs.removeNode(); prefs.flush() }
            }
        }
    }

    /** The sim's deterministic SD files (`fake_mov` in fake_lan.py). */
    private fun fakeMov(seed: Int, n: Int): ByteArray {
        val head = byteArrayOf(0, 0, 0, 0x14) + "ftypqt  ".encodeToByteArray() + byteArrayOf(0, 0, 2, 0) + "qt  ".encodeToByteArray()
        return head + ByteArray(n) { i -> (((i * 31 + seed * 17) xor (i shr 3)) and 0xFF).toByte() }
    }

    /** LawMate PV cameras on the sim: Novatek (PV-CC10W coffee cup) :8085 + events :3333, HiSilicon (PV-WT20W) :8086. */
    @Test
    fun pvCamerasNovatekAndHisilicon() {
        if (System.getenv("LOCAL_HUB_LIVE") != "1") return
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val http = HttpClient(CIO) { expectSuccess = false; install(HttpTimeout) { requestTimeoutMillis = 6_000 } }
            val prefs = java.util.prefs.Preferences.userRoot().node("homecore-livetest-pv-${System.nanoTime()}")
            val notices = java.util.concurrent.CopyOnWriteArrayList<com.homecore.smarthome.integration.camera.pv.PvNotice>()
            val noticeJob = scope.launch { com.homecore.smarthome.integration.camera.pv.PvCameras.notices.collect { notices += it } }
            try {
                http.get("http://127.0.0.1:8085/sim/reset"); http.get("http://127.0.0.1:8086/sim/reset")
                val storage = SettingsPreferencesStorage(PreferencesSettings(prefs))
                val hub = LocalHubRepository(scope, DebugLogger(), storage, http) { println("NOTIFY $it") }
                hub.connect()
                suspend fun device(name: String) = withTimeout(20_000) { hub.devices.first { l -> l.any { it.name == name && it.isOnline } } }.first { it.name == name }

                // ---------------- Novatek
                hub.addIntegration(IntegrationConfig("", IntegrationKind.PV_NOVATEK, "Coffee Cup", "127.0.0.1", port = 8085, pvEventPort = 3333))
                val cup = device("Coffee Cup")
                assertEquals("PV-CC10W", cup.model)
                assertEquals(CameraStreamKind.RTSP, cup.streamKind)
                assertEquals("rtsp://127.0.0.1/xxxx.mov", cup.streamUrl)
                assertEquals(false, cup.hasAudio)
                val cam = assertNotNull(com.homecore.smarthome.integration.camera.pv.PvCameras.get(cup.id))
                withTimeout(10_000) { cam.state.first { it.eventsConnected && it.totalBytes != null } }
                assertEquals(com.homecore.smarthome.integration.camera.pv.PvFamily.NOVATEK, cam.state.value.family)
                assertEquals(60, hub.devices.value.first { it.id == cup.id }.batteryPercent, "battery level 1 = medium")
                println("✓ PV Novatek online: ${cam.state.value}")
                val nvt = com.homecore.smarthome.integration.camera.pv.NovatekClient(http, "127.0.0.1", 8085)

                val paused = java.util.concurrent.CopyOnWriteArrayList<Boolean>()
                val pauseJob = scope.launch { cam.streamPaused.collect { paused += it } }
                val started = async { withTimeout(10_000) { cam.events.first { it.type == NvtEventType.RECORD_STARTED } } }
                kotlinx.coroutines.delay(100)
                cam.setRecording(true)
                started.await()
                assertTrue(nvt.recording(), "2024 = 2 while recording")
                assertEquals(2L, nvt.cmd(2024).value)
                assertTrue(cam.state.value.recording)
                withTimeout(5_000) { cam.streamPaused.first { !it } }
                assertTrue(paused.contains(true), "RTSP paused around the record command: $paused")
                pauseJob.cancel()
                assertTrue(notices.any { it.event.type == NvtEventType.RECORD_STARTED && it.fromApp }, "own command is marked fromApp")
                kotlinx.coroutines.delay(1_200)
                val stopped = async { withTimeout(10_000) { cam.events.first { it.type == NvtEventType.RECORD_STOPPED } } }
                kotlinx.coroutines.delay(100)
                cam.setRecording(false)
                stopped.await()
                assertTrue(!nvt.recording() && !cam.state.value.recording)
                println("✓ PV record start/stop with :3333 events")

                // Button on the cup (no app command) → a notice the app shows.
                kotlinx.coroutines.delay(5_200)
                http.get("http://127.0.0.1:8085/sim/button")
                withTimeout(10_000) { cam.state.first { it.recording } }
                assertTrue(withTimeout(5_000) { while (notices.none { it.event.type == NvtEventType.RECORD_STARTED && !it.fromApp }) kotlinx.coroutines.delay(50); true })
                assertEquals("Coffee Cup: recording started on the camera", com.homecore.smarthome.ui.camera.pvNoticeText(notices.last { it.event.type == NvtEventType.RECORD_STARTED }, false)?.first)
                http.get("http://127.0.0.1:8085/sim/button")
                withTimeout(10_000) { cam.state.first { !it.recording } }
                println("✓ PV device-button events")

                cam.takePhoto()
                cam.setMic(false)
                assertEquals(false, cam.state.value.settings.micOn)
                assertEquals(1, nvt.settings()[2007], "mic off = par 1 on the wire")
                cam.setResolution(1)
                assertEquals(1, cam.state.value.settings.resolution)
                cam.setDatestamp(false); cam.setMotion(true)
                assertEquals(false, cam.state.value.settings.datestampOn); assertEquals(true, cam.state.value.settings.motionOn)

                // Listing while recording: the integration stops recording, lists, restarts.
                cam.setRecording(true)
                val files = cam.listFiles()
                assertTrue(nvt.recording(), "recording resumed after listing")
                cam.setRecording(false)
                println("✓ PV files: ${files.map { "${it.name}(${it.size}${if (it.locked) ",locked" else ""})" }}")
                assertTrue(files.size >= 6, "3 seeded + recordings + photo")
                assertEquals(files.sortedByDescending { it.time }.map { it.time }, files.map { it.time }, "newest first")
                assertTrue(files.any { it.isPhoto && it.name != "2025_0101_121500_003.JPG" }, "photo taken onto the card")
                val mov = files.first { it.name == "2025_0101_120000_001.MOV" }
                val done = withTimeout(15_000) { cam.download(mov).toList().last() } as com.homecore.smarthome.integration.camera.pv.PvTransfer.Done
                val bytes = done.readBytes().also { done.temp.delete() }
                assertContentEquals(fakeMov(1, 24000), bytes)
                assertNotNull(cam.thumbnail(mov), "4001 thumbnail")
                cam.deleteFile(mov)
                assertTrue(cam.listFiles().none { it.path == mov.path })
                val locked = files.first { it.locked }
                assertTrue(runCatching { cam.deleteFile(locked) }.isFailure, "locked file refused")
                println("✓ PV download ${bytes.size} B matches, delete ok, locked refused")

                // ---------------- HiSilicon
                hub.addIntegration(IntegrationConfig("", IntegrationKind.PV_NOVATEK, "Hisi Cam", "127.0.0.1", port = 8086))
                val hd = device("Hisi Cam")
                assertEquals("PV-WT20W", hd.model)
                assertEquals("rtsp://127.0.0.1:554/livestream/1", hd.streamUrl)
                val hc = assertNotNull(com.homecore.smarthome.integration.camera.pv.PvCameras.get(hd.id))
                withTimeout(10_000) { hc.state.first { it.batteryPercent != null && it.totalBytes != null } }
                val hs = hc.state.value
                assertEquals(com.homecore.smarthome.integration.camera.pv.PvFamily.HISILICON, hs.family)
                assertEquals(76, hs.batteryPercent); assertEquals(30000L * 1024 * 1024, hs.totalBytes)
                assertEquals(true, hs.settings.micOn); assertEquals(0, hs.settings.resolution); assertEquals(true, hs.ledOn)
                assertTrue(!hs.capabilities.motion && hs.capabilities.led)
                val hisi = com.homecore.smarthome.integration.camera.pv.HisiClient(http, "127.0.0.1", 8086)
                hc.setRecording(true); assertTrue(hisi.recording())
                hc.setRecording(false); assertTrue(!hisi.recording())
                hc.takePhoto()
                hc.setLed(false); assertEquals(false, hisi.led())
                hc.setFps(1); assertEquals("1080P25", hisi.mediaMode())
                val hf = hc.listFiles()
                println("✓ PV HiSilicon files: ${hf.map { it.path }}")
                assertTrue(hf.size >= 5)
                val mp4 = hf.first { it.path == "sd/VIDEO/2025_0102_090000.MP4" }
                val hdone = withTimeout(15_000) { hc.download(mp4).toList().last() } as com.homecore.smarthome.integration.camera.pv.PvTransfer.Done
                assertContentEquals(fakeMov(7, 26000), hdone.readBytes().also { hdone.temp.delete() })
                assertNotNull(hc.thumbnail(mp4), ".THM thumbnail")
                assertTrue(runCatching { hc.deleteFile(hf.first { it.locked }) }.isFailure)
                hc.deleteFile(mp4)
                assertTrue(hc.listFiles().none { it.path == mp4.path })
                println("✓ PV HiSilicon record/photo/settings/download/delete")

                // ---------------- Scanner finds both families; pairing creates a PV integration.
                hub.removeIntegration(hub.integrations.value.first { it.config.name == "Hisi Cam" }.config.id)
                for ((port, model) in listOf(8085 to "PV-CC10W", 8086 to "PV-WT20W")) {
                    val detector = com.homecore.smarthome.discovery.LanCameraDetector(
                        http,
                        com.homecore.smarthome.discovery.CameraProbeOptions(scanSubnets = false, extraHosts = listOf("127.0.0.1"), httpPorts = emptyList(),
                            v720Gateway = null, onvif = false, pvPort = port, pvGateways = emptyList()),
                        localIp = { null },
                    )
                    val hits = withTimeout(20_000) { detector.detect().toList() }.filter { it.isPv }
                    println("  scan :$port → $hits")
                    assertEquals(1, hits.size)
                    assertEquals(model, hits.first().label)
                    assertEquals("pv://127.0.0.1", hits.first().id)
                    if (port == 8086) {
                        val paired = hub.pair(DiscoveredDevice("p", "PV · $model", DeviceType.CAMERA, Protocol.WIFI, hits.first().pairAddress, -50), RoomId.ALL).getOrThrow()
                        assertEquals(model, paired.model)
                        assertTrue(hub.integrations.value.any { it.config.kind == IntegrationKind.PV_NOVATEK && it.config.port == 8086 })
                    }
                }
                println("✓ PV scanner found Novatek + HiSilicon sims, pair() created a PV integration")
                hub.disconnect()
            } finally {
                noticeJob.cancel()
                scope.cancel()
                runCatching { prefs.removeNode(); prefs.flush() }
            }
        }
    }
}


/** Native integrations (Hue, Sonos, Open-Meteo, iCal) against the simulator, over plain HTTP (`options.scheme=http`). */
class NativeIntegrationsLiveTest {
    private fun get(url: String): String = java.net.URL(url).openStream().use { it.readBytes().decodeToString() }

    @Test
    fun hueSonosWeatherCalendar() {
        if (System.getenv("LOCAL_HUB_LIVE") != "1") return
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val http = HttpClient(CIO) { expectSuccess = false; install(HttpTimeout) { requestTimeoutMillis = 6_000 } }
            val prefs = java.util.prefs.Preferences.userRoot().node("homecore-livetest-native-${System.nanoTime()}")
            val notes = java.util.concurrent.CopyOnWriteArrayList<String>()
            try {
                get("http://127.0.0.1:8087/sim/reset"); get("http://127.0.0.1:8088/sim/reset")
                val hub = LocalHubRepository(scope, DebugLogger(), SettingsPreferencesStorage(PreferencesSettings(prefs)), http, useEntityLayer = true) { notes += it }
                hub.connect()
                val rt = hub.entityRuntime!!
                suspend fun until(label: String, ms: Long = 15_000, pred: () -> Boolean) {
                    val ok = withTimeoutOrNull(ms) { while (!pred()) kotlinx.coroutines.delay(100); true } ?: false
                    if (!ok) { println("✗ $label"); rt.states.states.value.keys.sorted().forEach { println("   have $it=${rt.states[it]?.state}") }; hub.integrations.value.forEach { println("   int ${it.config.kind} ${it.health}") }; error("timeout: $label") }
                    println("✓ $label")
                }

                // ---------------- Hue: link-button pairing, then entities, services, SSE push
                val pairing = scope.async { runCatching { hub.pairHue("127.0.0.1", 8087, scheme = "http", timeoutMs = 10_000, pollMs = 200) } }
                kotlinx.coroutines.delay(700)
                assertTrue(pairing.isActive, "pairing waits for the link button")
                get("http://127.0.0.1:8087/sim/press-link")
                val paired = pairing.await().getOrThrow()
                assertEquals("simhuekey0123456789", paired.appKey); assertEquals("001788FFFE5111AB", paired.bridgeId)
                println("✓ Hue link-button pairing (app key received, never logged)")
                hub.addIntegration(IntegrationConfig("", IntegrationKind.HUE, "Hue", "127.0.0.1", port = 8087, password = paired.appKey, options = mapOf("scheme" to "http", "allow_insecure_test" to "true")))
                until("Hue light + sensors on the entity layer") { rt.states.entityIds("light").any { rt.states[it]?.state == "off" } && rt.states.entityIds("sensor").any { rt.states[it]?.state == "20.5" } }
                val light = rt.states.entityIds("light").single()
                rt.services.call("light", "turn_on", buildJsonObject { put("brightness_pct", 80); put("color_temp_kelvin", 2700) }, com.homecore.smarthome.entity.ServiceTarget.entities(light)).getOrThrow()
                until("light.turn_on reached the bridge and came back over SSE") { rt.states[light]?.state == "on" && get("http://127.0.0.1:8087/sim/state").contains("\"brightness\": 80") }
                val body = get("http://127.0.0.1:8087/sim/state")
                assertTrue("\"mirek\": 370" in body, body)
                // Legacy path: the same light is a SmartDevice and takes a DeviceCommand.
                val legacy = withTimeout(10_000) { hub.devices.first { l -> l.any { it.name == "Sim Lamp" } } }.first { it.name == "Sim Lamp" }
                hub.sendCommand(DeviceCommand(legacy.id, isOn = false)).getOrThrow()
                until("legacy SmartDevice power-off → bridge → SSE") { rt.states[light]?.state == "off" }
                val events = java.util.concurrent.CopyOnWriteArrayList<String>()
                val sub = scope.launch { rt.bus.subscribe("hue_event").collect { events += it.data["type"]?.jsonPrimitive?.content.orEmpty() } }
                kotlinx.coroutines.delay(300)
                get("http://127.0.0.1:8087/sim/button?event=long_press")
                until("Hue button press fired hue_event") { "long_press" in events }
                get("http://127.0.0.1:8087/sim/motion?on=1")
                until("Hue motion sensor pushed") { rt.states.entityIds("binary_sensor").any { rt.states[it]?.state == "on" } }
                sub.cancel()
                assertTrue(hub.integrations.value.none { it.config.password.isNotEmpty() && notes.any { n -> it.config.password in n } }, "app key must not appear in notifications")

                // ---------------- Sonos
                hub.addIntegration(IntegrationConfig("", IntegrationKind.SONOS, "Sim Sonos", "127.0.0.1", port = 8088))
                until("Sonos media_player") { rt.states.entityIds("media_player").any { rt.states[it]?.attributes?.get("volume_level")?.jsonPrimitive?.content == "0.2" } }
                val mp = rt.states.entityIds("media_player").single()
                rt.services.call("media_player", "volume_set", buildJsonObject { put("volume_level", 0.4) }, com.homecore.smarthome.entity.ServiceTarget.entities(mp)).getOrThrow()
                rt.services.call("media_player", "play_media", buildJsonObject { put("media_content_id", "http://127.0.0.1/a.mp3"); put("media_content_type", "music") }, com.homecore.smarthome.entity.ServiceTarget.entities(mp)).getOrThrow()
                until("Sonos SOAP: SetVolume, SetAVTransportURI, Play → state playing") { rt.states[mp]?.state == "playing" && get("http://127.0.0.1:8088/sim/state").let { "\"volume\": 40" in it && "a.mp3" in it } }
                rt.services.call("media_player", "media_pause", JsonObject(emptyMap()), com.homecore.smarthome.entity.ServiceTarget.entities(mp)).getOrThrow()
                until("Sonos pause") { rt.states[mp]?.state == "paused" }

                // ---------------- Weather + calendar
                hub.addIntegration(IntegrationConfig("", IntegrationKind.WEATHER, "Sim Weather", "127.0.0.1", port = 8089, options = mapOf("scheme" to "http", "latitude" to "52.1", "longitude" to "4.3")))
                until("weather entity + sensors") { rt.states.entityIds("weather").any { rt.states[it]?.state == "partlycloudy" } && rt.states.entityIds("sensor").any { rt.states[it]?.state == "18.5" } }
                val wx = rt.states.entityIds("weather").single()
                val fc = rt.services.callWithResponse("weather", "get_forecasts", buildJsonObject { put("type", "daily") }, com.homecore.smarthome.entity.ServiceTarget.entities(wx)).getOrThrow()!!
                assertEquals(3, fc[wx]!!.jsonObject["forecast"]!!.jsonArray.size)
                println("✓ weather.get_forecasts daily = 3 days")
                hub.addIntegration(IntegrationConfig("", IntegrationKind.CALENDAR, "Sim Calendar", "127.0.0.1", options = mapOf("url" to "http://127.0.0.1:8089/feed.ics", "mode" to "ical")))
                until("calendar entity on (event running now)") { rt.states.entityIds("calendar").any { rt.states[it]?.state == "on" && rt.states[it]?.attributes?.get("message")?.jsonPrimitive?.content == "Sim Meeting" } }
                val cal = rt.states.entityIds("calendar").single()
                val ev = rt.services.callWithResponse("calendar", "get_events", buildJsonObject { put("duration", buildJsonObject { put("days", 2) }) }, com.homecore.smarthome.entity.ServiceTarget.entities(cal)).getOrThrow()!!
                val names = ev[cal]!!.jsonObject["events"]!!.jsonArray.map { it.jsonObject["summary"]!!.jsonPrimitive.content }
                assertTrue("Sim Dinner" in names && "Sim Meeting" in names && "Sim Standup" in names, names.toString())
                println("✓ calendar.get_events $names")
                assertTrue(hub.integrations.value.all { it.health is IntegrationHealth.Online }, hub.integrations.value.map { "${it.config.kind} ${it.health}" }.toString())
            } finally {
                scope.cancel()
                runCatching { prefs.removeNode(); prefs.flush() }
            }
        }
    }
}

/** Asks the simulator what its V720 camera received (sim-only code 9000, answered with a 9001 JSON: talk-back counters + the 502 contents seen). */
private fun simV720Stats(): JsonObject = java.net.Socket("127.0.0.1", 6123).use { sk ->
    sk.soTimeout = 3_000
    sk.getOutputStream().apply { write(V720Messages.json(buildJsonObject { put("code", 9000) }).encode()); flush() }
    val dec = V720StreamDecoder(); val buf = ByteArray(16 * 1024); val input = sk.getInputStream()
    var found: JsonObject? = null
    while (found == null) {
        val n = input.read(buf)
        check(n >= 0) { "sim closed the connection" }
        found = dec.feed(buf, n).firstNotNullOfOrNull { p -> p.json()?.takeIf { it["code"]?.jsonPrimitive?.int == 9001 } }
    }
    found
}
