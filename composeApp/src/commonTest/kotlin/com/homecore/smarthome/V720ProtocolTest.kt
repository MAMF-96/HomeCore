package com.homecore.smarthome

import com.homecore.smarthome.debug.DebugLogger
import com.homecore.smarthome.integration.camera.v720.ALaw
import com.homecore.smarthome.integration.camera.v720.V720
import com.homecore.smarthome.integration.camera.v720.V720BaseInfo
import com.homecore.smarthome.integration.camera.v720.V720FrameAssembler
import com.homecore.smarthome.integration.camera.v720.V720Header
import com.homecore.smarthome.integration.camera.v720.V720Integration
import com.homecore.smarthome.integration.camera.v720.V720Messages
import com.homecore.smarthome.integration.camera.v720.V720Packet
import com.homecore.smarthome.integration.camera.v720.V720StreamDecoder
import com.homecore.smarthome.integration.camera.v720.V720Streams
import com.homecore.smarthome.integration.camera.v720.v720AudioPayload
import com.homecore.smarthome.integration.net.TcpConnection
import com.homecore.smarthome.model.CameraAction
import com.homecore.smarthome.model.CameraStreamKind
import com.homecore.smarthome.model.DeviceCommand
import com.homecore.smarthome.model.IntegrationConfig
import com.homecore.smarthome.model.IntegrationHealth
import com.homecore.smarthome.model.IntegrationKind
import com.homecore.smarthome.model.normalizeV720DeviceId
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.writeByteArray
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun hex(s: String): ByteArray = s.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()

private fun header(len: Int, cmd: Int, flag: Int = 0, fwd: ByteArray = V720.ASCII_ZERO_FORWARD_ID): ByteArray =
    byteArrayOf(len.toByte(), (len shr 8).toByte(), 0, 0, cmd.toByte(), (cmd shr 8).toByte(), flag.toByte(), 0) + fwd + byteArrayOf(0, 0, 0, 0)

/** Fake JPEG: SOI, filler (no FF), EOI. */
private fun fakeJpeg(size: Int, seed: Int = 1): ByteArray =
    ByteArray(size) { i -> ((i * 31 + seed) % 200 + 1).toByte() }.also {
        it[0] = 0xFF.toByte(); it[1] = 0xD8.toByte(); it[size - 2] = 0xFF.toByte(); it[size - 1] = 0xD9.toByte()
    }

/** AP-mode framing seen in the capture: 1004-byte chunks, last chunk + `00 <u32 LE size>`. */
private fun apFragments(jpeg: ByteArray, chunk: Int = 1004): List<V720Packet> {
    val trailer = byteArrayOf(0, jpeg.size.toByte(), (jpeg.size shr 8).toByte(), (jpeg.size shr 16).toByte(), (jpeg.size shr 24).toByte())
    val all = jpeg + trailer
    return all.toList().chunked(chunk).mapIndexed { i, c -> V720Packet(V720.CMD_JPEG, c.toByteArray(), pkgId = i.toLong(), forwardId = V720.NULL_FORWARD_ID) }
}

class V720ProtocolTest {
    @Test
    fun decodesFakeServerRegistrationResponse() {
        // fake_server.md: `19 00 00 00 00 00 ff 00 ff×8 00 00 00 00` + {"code":101,"status":200}
        val raw = hex("190000000000ff00ffffffffffffffff00000000") + """{"code":101,"status":200}""".encodeToByteArray()
        val h = V720Header.decode(raw)
        assertEquals(25, h.payloadLength); assertEquals(0, h.cmd); assertEquals(255, h.msgFlag); assertEquals(0, h.dealFlag)
        assertContentEquals(ByteArray(8) { -1 }, h.forwardId); assertEquals(0L, h.pkgId)
        val p = V720Packet.decode(raw)
        val j = assertNotNull(p.json())
        assertEquals(101, j["code"]!!.jsonPrimitive.int); assertEquals(200, j["status"]!!.jsonPrimitive.int)
        assertContentEquals(raw, p.encode())
    }

    @Test
    fun matchesPythonProtUdpVector() {
        // prot_udp.py tests(): heartbeat cmd, msg_flag 12, 6-byte payload, ASCII "00000000" forward id.
        val raw = byteArrayOf(6, 0, 0, 0, 100, 0, 12, 0) + "00000000".encodeToByteArray() + byteArrayOf(0, 0, 0, 0, 1, 2, 3, 4, 5, 6)
        val p = V720Packet.decode(raw)
        assertEquals(100, p.cmd); assertEquals(12, p.msgFlag); assertContentEquals(byteArrayOf(1, 2, 3, 4, 5, 6), p.payload)
        assertContentEquals(raw, p.encode())
        assertContentEquals(header(0, 100), V720Messages.heartbeat().encode())
    }

    @Test
    fun encodesCommandsExactlyAsTheRealCapture() {
        val id = "22000022A2AA"
        fun json(p: V720Packet) = p.payload.decodeToString()
        assertEquals("""{"code":501,"target":"$id","token":"This is TEST token","unixTimer":1675351374}""", json(V720Messages.connect(id, 1675351374)))
        assertEquals("""{"code":502,"content":{"code":4,"devTarget":"$id","unixTimer":1675351374}}""", json(V720Messages.baseInfo(id, 1675351374)))
        assertEquals("""{"code":502,"content":{"code":3,"devTarget":"$id"}}""", json(V720Messages.startLive(id)))
        assertEquals("""{"code":502,"content":{"code":0,"devTarget":"$id"}}""", json(V720Messages.stopLive(id)))
        assertEquals("""{"code":502,"content":{"IrLed":1,"code":202,"devTarget":"$id"}}""", json(V720Messages.irLed(id, true)))
        assertEquals("""{"code":502,"content":{"code":216,"devTarget":"$id","mirrorFlip":4}}""", json(V720Messages.flip(id, true)))
        assertEquals("""{"code":502,"content":{"code":216,"devTarget":"$id","mirrorFlip":0}}""", json(V720Messages.flip(id, false)))
        assertEquals("""{"code":502,"content":{"code":299,"devTarget":"$id"}}""", json(V720Messages.reboot(id)))
        val start = V720Messages.startLive(id).encode()
        assertContentEquals(header(60, 0) + json(V720Messages.startLive(id)).encodeToByteArray(), start)
        // 114 / 115 probes: empty payload, all-zero forward id.
        assertContentEquals(hex("00000000 7300 00 00 0000000000000000 00000000"), V720Messages.liveMotion().encode())
        assertContentEquals(hex("00000000 7200 00 00 0000000000000000 00000000"), V720Messages.directMotion().encode())
    }

    @Test
    fun parsesBaseInfoFromCapture() {
        val raw = """{"code":502 , "target": "22000022A2AA", "content": { "code":       4, "IrLed":      0, "devPower":   88, "speedGrade": 1, "moveAlert":  0, "sdMoveMode": 0, "wifiName": "NAXCLOW", "instLed":    1, "sdDevStatus": 1, "mirrorFlip":   0 , "version":  "202212011602" } }"""
        val p = V720Packet.decode(header(raw.length, 0, fwd = ByteArray(8)) + raw.encodeToByteArray())
        val info = V720BaseInfo.parse(p.json()!!["content"]!!.jsonObject)
        assertEquals(V720BaseInfo(irLed = false, battery = 88, mirrorFlip = 0, version = "202212011602", wifiName = "NAXCLOW", sdCard = true), info)
    }

    @Test
    fun streamDecoderSplitsArbitraryChunks() {
        val packets = listOf(V720Messages.liveMotion(), V720Messages.startLive("X"), V720Packet(V720.CMD_G711, ByteArray(800) { 0x55 }))
        val stream = packets.fold(ByteArray(0)) { a, p -> a + p.encode() }
        for (size in listOf(1, 7, 19, 20, 21, 333, stream.size)) {
            val dec = V720StreamDecoder()
            val out = stream.toList().chunked(size).flatMap { dec.feed(it.toByteArray()) }
            assertEquals(listOf(115, 0, 4), out.map { it.cmd }, "chunk $size")
            assertEquals(800, out[2].payload.size)
        }
    }

    @Test
    fun reassemblesApModeFrames() {
        // Capture tail: `… ff d9 00 d3 48 00 00` → frame size 0x48d3 = 18643 = 18 × 1004 + 571.
        val tail = hex("ffd900d3480000")
        assertEquals(18643L, (tail[3].toLong() and 0xFF) or ((tail[4].toLong() and 0xFF) shl 8))
        val a = V720FrameAssembler()
        val jpeg = fakeJpeg(18643)
        val frags = apFragments(jpeg)
        assertEquals(19, frags.size); assertEquals(576, frags.last().payload.size) // same shape as the capture
        val out = frags.mapNotNull { a.accept(it) }
        assertEquals(1, out.size); assertContentEquals(jpeg, out[0])
        // A lost middle packet drops that frame; the next one is fine.
        val second = fakeJpeg(3000, 7)
        val lossy = apFragments(fakeJpeg(3000, 3)).filterIndexed { i, _ -> i != 1 }
        assertTrue((lossy + apFragments(second)).mapNotNull { a.accept(it) }.let { it.size == 1 && it[0].contentEquals(second) })
        // Audio packets interleaved are ignored by the assembler.
        assertNull(a.accept(V720Packet(V720.CMD_G711, ByteArray(800))))
    }

    @Test
    fun emitsTrailerlessApFrameEndingInEoi() {
        // Final chunk lacks the 5-byte size trailer but the frame ends in FFD9: emitted anyway (a9_live.py behaviour).
        val a = V720FrameAssembler()
        val jpeg = fakeJpeg(2500)
        val frags = jpeg.toList().chunked(1004).mapIndexed { i, c -> V720Packet(V720.CMD_JPEG, c.toByteArray(), pkgId = i.toLong(), forwardId = V720.NULL_FORWARD_ID) }
        val out = frags.mapNotNull { a.accept(it) }
        assertEquals(1, out.size); assertContentEquals(jpeg, out[0])
        // Trailer present but size off (FFD9 at len-7, declared size fits the data): cut at the FFD9, trailer dropped.
        val withBadTrailer = V720Packet(V720.CMD_JPEG, jpeg + byteArrayOf(0, 2, 0, 0, 0), forwardId = V720.NULL_FORWARD_ID)
        assertContentEquals(jpeg, assertNotNull(a.accept(withBadTrailer)))
        // Trailing trailer packet after an early-emitted frame is ignored, not glued onto the next frame.
        assertNull(a.accept(V720Packet(V720.CMD_JPEG, byteArrayOf(0, 2, 0, 0, 0), forwardId = V720.NULL_FORWARD_ID)))
    }

    @Test
    fun reassemblesStaModeFlags() {
        val a = V720FrameAssembler()
        val jpeg = fakeJpeg(2500)
        val trailer = byteArrayOf(0, jpeg.size.toByte(), (jpeg.size shr 8).toByte(), 0, 0)
        assertNull(a.accept(V720Packet(V720.CMD_JPEG, jpeg.copyOfRange(0, 1000), V720.FLAG_HEAD)))
        assertNull(a.accept(V720Packet(V720.CMD_JPEG, jpeg.copyOfRange(1000, 2000), V720.FLAG_BODY)))
        assertContentEquals(jpeg, a.accept(V720Packet(V720.CMD_JPEG, jpeg.copyOfRange(2000, 2500) + trailer, V720.FLAG_END)))
        // Orphan END (HEAD missed) is dropped.
        assertNull(a.accept(V720Packet(V720.CMD_JPEG, jpeg.copyOfRange(2000, 2500) + trailer, V720.FLAG_END)))
        assertContentEquals(jpeg, a.accept(V720Packet(V720.CMD_JPEG, jpeg, V720.FLAG_FINISH)))
        assertEquals(795, v720AudioPayload(V720Packet(V720.CMD_G711, ByteArray(800), V720.FLAG_FINISH))!!.size)
        assertEquals(800, v720AudioPayload(V720Packet(V720.CMD_G711, ByteArray(800)))!!.size)
    }

    @Test
    fun decodesALaw() {
        // ITU-T G.711 reference values.
        assertEquals(8, ALaw.decodeSample(0xD5)); assertEquals(-8, ALaw.decodeSample(0x55))
        assertEquals(32256, ALaw.decodeSample(0xAA)); assertEquals(-32256, ALaw.decodeSample(0x2A))
        assertEquals(5504, ALaw.decodeSample(0x80))
        assertContentEquals(shortArrayOf(8, -8, 32256), ALaw.decode(byteArrayOf(0xD5.toByte(), 0x55, 0xAA.toByte())))
    }

    @Test
    fun normalisesPastedCameraIds() {
        assertEquals("22000C013F96", normalizeV720DeviceId("Nax_ 22000c013f96"))
        assertEquals("22000C013F96", normalizeV720DeviceId("  22000C013F96 "))
        assertEquals("", normalizeV720DeviceId(""))
    }

    /** Full session against an in-memory fake camera: handshake order, demand-driven live, frames, audio, IR. */
    @Test
    fun integrationRunsSessionAgainstFakeCamera() = runTest {
        val toCam = Channel<V720Packet>(Channel.UNLIMITED)
        val camScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val dial: suspend (String, Int) -> TcpConnection = { _, _ ->
            val up = ByteChannel(); val down = ByteChannel()
            camScope.launch { fakeCamera(up, down, toCam) }
            object : TcpConnection {
                override val input: ByteReadChannel = down
                override val output: ByteWriteChannel = up
                override fun close() { up.close(); down.close() }
            }
        }
        val cfg = IntegrationConfig("v1", IntegrationKind.V720, "Cam", "192.168.169.1", 6123)
        val integration = V720Integration(cfg, DebugLogger(), dial)
        val hub = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            withContext(Dispatchers.Default) {
                withTimeout(10_000) {
                    integration.start(hub)
                    integration.health.first { it == IntegrationHealth.Online }
                    val d = integration.devices.first { it.firstOrNull()?.firmwareVersion != null }.single()
                    assertEquals(CameraStreamKind.V720, d.streamKind)
                    assertEquals("202212011602", d.firmwareVersion)
                    assertEquals(88, d.batteryPercent)
                    assertTrue(d.streamUrl!!.endsWith("/22000C013F96"))
                    val sent = mutableListOf<V720Packet>()
                    repeat(4) { sent += toCam.receive() } // 114 probe, 115, 501, 502/4
                    assertEquals(listOf(114, 115, 0, 0), sent.map { it.cmd })
                    assertEquals(501, sent[2].json()!!["code"]!!.jsonPrimitive.int)
                    assertEquals("22000C013F96", sent[2].json()!!["target"]!!.jsonPrimitive.content)
                    // Collecting frames starts the live stream (502 / code 3).
                    val stream = assertNotNull(V720Streams.get(d.id))
                    val frame = stream.frames.first()
                    assertEquals(0xFF.toByte(), frame[0]); assertEquals(0xD8.toByte(), frame[1])
                    assertEquals(2048, frame.size)
                    val start = generateSequence { toCam.tryReceive().getOrNull() }.firstOrNull { (it.json()?.get("content") as? JsonObject)?.get("code")?.jsonPrimitive?.int == 3 }
                    assertNotNull(start, "start-live sent")
                    assertEquals(800, stream.audio.first().size)
                    integration.send(d, DeviceCommand(d.id, cameraAction = CameraAction.IR_ON)).getOrThrow()
                    var ir: V720Packet
                    do { ir = toCam.receive() } while ((ir.json()?.get("content") as? JsonObject)?.get("code")?.jsonPrimitive?.int != 202)
                    assertEquals("""{"code":502,"content":{"IrLed":1,"code":202,"devTarget":"22000C013F96"}}""", ir.payload.decodeToString())
                    assertEquals(true, integration.devices.value.single().irLedOn)
                }
            }
        } finally {
            integration.stop()
            hub.cancel(); camScope.cancel()
        }
        assertNull(V720Streams.get("v1:camera"))
    }

    private suspend fun fakeCamera(fromApp: ByteChannel, toApp: ByteChannel, seen: Channel<V720Packet>) {
        val dec = V720StreamDecoder()
        val buf = ByteArray(4096)
        var live = false
        var n = 0
        suspend fun send(p: V720Packet) { toApp.writeByteArray(p.encode()); toApp.flush() }
        suspend fun json(s: String) = send(V720Packet(V720.CMD_JSON, s.encodeToByteArray(), forwardId = ByteArray(8)))
        CoroutineScope(kotlin.coroutines.coroutineContext).launch {
            while (true) {
                if (live) {
                    apFragments(fakeJpeg(2048, n++)).forEach { send(it) }
                    send(V720Packet(V720.CMD_G711, ByteArray(800) { 0x55 }, forwardId = ByteArray(8)))
                }
                kotlinx.coroutines.delay(50)
            }
        }
        while (true) {
            val r = fromApp.readAvailable(buf, 0, buf.size)
            if (r < 0) break
            for (p in dec.feed(buf, r)) {
                seen.send(p)
                val j = p.json()
                when {
                    p.cmd == V720.CMD_DIRECT_MOTION -> send(V720Packet(V720.CMD_DIRECT_MOTION, """{"devId":"22000C013F96","devName":"mini_camera","devModel":"A9" , "battery": 88 }""".encodeToByteArray(), forwardId = ByteArray(8)))
                    p.cmd == V720.CMD_LIVE_MOTION -> send(V720Packet(V720.CMD_LIVE_MOTION, forwardId = ByteArray(8)))
                    p.cmd == V720.CMD_HEARTBEAT -> send(V720Messages.heartbeat())
                    j?.get("code")?.jsonPrimitive?.int == 501 -> json("""{ "code":501, "target":"22000C013F96","status":200}""")
                    j?.get("code")?.jsonPrimitive?.int == 502 -> when ((j["content"] as JsonObject)["code"]!!.jsonPrimitive.int) {
                        4 -> json("""{"code":502 , "target": "22000C013F96", "content": { "code": 4, "IrLed": 0, "devPower": 88, "mirrorFlip": 0 , "version": "202212011602" } }""")
                        3 -> live = true
                        0 -> live = false
                    }
                }
            }
        }
    }
}
