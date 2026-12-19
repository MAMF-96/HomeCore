package com.homecore.smarthome.integration.camera.v720

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Naxclow "V720" / A9 mini-camera wire protocol, ported from intx82/a9-v720 (`prot_udp.py`, `prot_json_udp.py`,
 * `prot_ap.py`, `cmd_udp.py`, `v720_ap.py`, `v720_sta.py`) and checked against its `docs/live-tcp.pcapng.gz`
 * capture of a real camera in AP mode.
 *
 * Every message = 20-byte little-endian header (`<LHBB8sL`) + payload:
 * `u32 payloadLen · u16 cmd · u8 msgFlag · u8 dealFlag · 8 bytes forwardId · u32 pkgId`.
 */
object V720 {
    /** AP mode: the camera's own hotspot, camera at 192.168.169.1, everything over one TCP socket on 6123. */
    const val DEFAULT_HOST = "192.168.169.1"
    const val PORT = 6123
    const val HEADER_SIZE = 20

    // P2P_UDP_CMD_* (cmd_udp.py)
    const val CMD_JSON = 0
    const val CMD_JPEG = 1
    const val CMD_G711 = 4
    const val CMD_HEARTBEAT = 100
    const val CMD_DIRECT_MOTION = 114
    const val CMD_LIVE_MOTION = 115
    const val CMD_RETRANSMISSION_CONFIRM = 605

    // PROTOCOL_MSG_FLAG_* — used by the STA (cloud/UDP) data channel; AP-mode TCP frames carry flag 0.
    const val FLAG_HEAD = 250
    const val FLAG_BODY = 251
    const val FLAG_END = 252
    const val FLAG_FINISH = 255

    // JSON "code" values
    const val CODE_AP_CONNECT = 501
    const val CODE_AP_COMMAND = 502
    const val CODE_CLOSE_A_CLOSE_V = 0
    const val CODE_OPEN_A_OPEN_V = 3
    const val CODE_BASE_INFO = 4
    const val CODE_IR_LED = 202
    const val CODE_SET_WIFI = 204
    const val CODE_VIDEO_FLIP = 216
    const val CODE_REBOOT = 299

    /** `mirrorFlip` values sent by `v720_ap.flip()`: 0 normal, 4 flipped (CODE_MIRROR_FLIP_UP_DOWN). */
    const val MIRROR_NORMAL = 0
    const val MIRROR_FLIPPED = 4

    /** Constants the reference client sends; the camera does not check them in AP mode. */
    const val DEFAULT_TARGET = "deadbeef"
    const val DEFAULT_TOKEN = "This is TEST token"

    /** ASCII "00000000": what JSON / heartbeat messages carry (prot_udp.DEFAULT_FORWARD_ID). */
    val ASCII_ZERO_FORWARD_ID: ByteArray = ByteArray(8) { '0'.code.toByte() }
    /** All-zero forward id, used by the 114/115 probes in the reference capture. */
    val NULL_FORWARD_ID: ByteArray = ByteArray(8)

    /** End-of-frame trailer on the last JPEG packet: 1 byte (0) + u32 LE total frame size. */
    const val JPEG_TRAILER = 5

    /** Bigger payloads are treated as a desynchronised stream (camera max chunk is ~1 KB, JSON a few hundred bytes). */
    const val MAX_PAYLOAD = 256 * 1024
}

class V720Header(
    val payloadLength: Int,
    val cmd: Int,
    val msgFlag: Int,
    val dealFlag: Int,
    val forwardId: ByteArray,
    val pkgId: Long,
) {
    companion object {
        fun decode(b: ByteArray, offset: Int = 0): V720Header {
            if (b.size - offset < V720.HEADER_SIZE) throw V720ProtocolException("V720 header needs ${V720.HEADER_SIZE} bytes, got ${b.size - offset}")
            return V720Header(
                payloadLength = le32(b, offset).toInt(),
                cmd = le16(b, offset + 4),
                msgFlag = b[offset + 6].toInt() and 0xFF,
                dealFlag = b[offset + 7].toInt() and 0xFF,
                forwardId = b.copyOfRange(offset + 8, offset + 16),
                pkgId = le32(b, offset + 16),
            )
        }
    }
}

class V720Packet(
    val cmd: Int,
    val payload: ByteArray = ByteArray(0),
    val msgFlag: Int = 0,
    val dealFlag: Int = 0,
    val forwardId: ByteArray = V720.ASCII_ZERO_FORWARD_ID,
    val pkgId: Long = 0,
) {
    init { require(forwardId.size == 8) { "forwardId must be 8 bytes" } }

    fun encode(): ByteArray {
        val out = ByteArray(V720.HEADER_SIZE + payload.size)
        putLe32(out, 0, payload.size.toLong())
        out[4] = (cmd and 0xFF).toByte(); out[5] = ((cmd shr 8) and 0xFF).toByte()
        out[6] = msgFlag.toByte(); out[7] = dealFlag.toByte()
        forwardId.copyInto(out, 8)
        putLe32(out, 16, pkgId)
        payload.copyInto(out, V720.HEADER_SIZE)
        return out
    }

    /** JSON payload, or null if this is not a JSON packet / not valid JSON. */
    fun json(): JsonObject? =
        if (cmd != V720.CMD_JSON && cmd != V720.CMD_DIRECT_MOTION) null
        else runCatching { V720Json.parseToJsonElement(payload.decodeToString()) as? JsonObject }.getOrNull()

    companion object {
        /** Decodes one whole packet from [b]. Throws [V720ProtocolException] on a bad or truncated length. */
        fun decode(b: ByteArray): V720Packet {
            val h = V720Header.decode(b)
            if (h.payloadLength < 0 || h.payloadLength > V720.MAX_PAYLOAD) throw V720ProtocolException("Bad V720 packet length ${h.payloadLength}")
            val available = b.size - V720.HEADER_SIZE
            if (h.payloadLength > available) throw V720ProtocolException("Truncated V720 packet: header announces ${h.payloadLength} payload bytes, $available available")
            return V720Packet(h.cmd, b.copyOfRange(V720.HEADER_SIZE, V720.HEADER_SIZE + h.payloadLength), h.msgFlag, h.dealFlag, h.forwardId, h.pkgId)
        }
    }
}

internal val V720Json = Json { ignoreUnknownKeys = true; isLenient = true }

/** Messages the app sends, byte-for-byte as in the reference capture (compact JSON, same key order). */
object V720Messages {
    fun json(obj: JsonObject) = V720Packet(V720.CMD_JSON, obj.toString().encodeToByteArray())

    /** `cmd 114` probe: camera answers `{"devId":…,"devName":…,"devModel":…,"battery":…}`. */
    fun directMotion() = V720Packet(V720.CMD_DIRECT_MOTION, forwardId = V720.NULL_FORWARD_ID)
    /** `cmd 115`: opens a live/control session (camera echoes an empty 115). */
    fun liveMotion() = V720Packet(V720.CMD_LIVE_MOTION, forwardId = V720.NULL_FORWARD_ID)
    fun heartbeat() = V720Packet(V720.CMD_HEARTBEAT)

    fun connect(target: String, unixTime: Long) = json(buildJsonObject {
        put("code", V720.CODE_AP_CONNECT); put("target", target); put("token", V720.DEFAULT_TOKEN); put("unixTimer", unixTime)
    })

    /** `{"code":502,"content":{…}}` — AP command wrapper (prot_ap.py). */
    fun apCommand(content: JsonObject) = json(buildJsonObject { put("code", V720.CODE_AP_COMMAND); put("content", content) })

    fun baseInfo(target: String, unixTime: Long) = apCommand(buildJsonObject {
        put("code", V720.CODE_BASE_INFO); put("devTarget", target); put("unixTimer", unixTime)
    })
    fun startLive(target: String) = apCommand(buildJsonObject { put("code", V720.CODE_OPEN_A_OPEN_V); put("devTarget", target) })
    fun stopLive(target: String) = apCommand(buildJsonObject { put("code", V720.CODE_CLOSE_A_CLOSE_V); put("devTarget", target) })
    fun irLed(target: String, on: Boolean) = apCommand(buildJsonObject {
        put("IrLed", if (on) 1 else 0); put("code", V720.CODE_IR_LED); put("devTarget", target)
    })
    fun flip(target: String, flipped: Boolean) = apCommand(buildJsonObject {
        put("code", V720.CODE_VIDEO_FLIP); put("devTarget", target); put("mirrorFlip", if (flipped) V720.MIRROR_FLIPPED else V720.MIRROR_NORMAL)
    })
    fun reboot(target: String) = apCommand(buildJsonObject { put("code", V720.CODE_REBOOT); put("devTarget", target) })
}

/** What the camera's base-info (502 / content code 4) reply tells us. */
data class V720BaseInfo(
    val irLed: Boolean?,
    val battery: Int?,
    val mirrorFlip: Int?,
    val version: String?,
    val wifiName: String?,
    val sdCard: Boolean?,
) {
    companion object {
        fun parse(content: JsonObject): V720BaseInfo {
            fun i(k: String) = (content[k] as? JsonPrimitive)?.content?.trim()?.toIntOrNull()
            fun s(k: String) = (content[k] as? JsonPrimitive)?.content?.trim()?.ifEmpty { null }
            return V720BaseInfo(
                irLed = i("IrLed")?.let { it != 0 }, battery = i("devPower"), mirrorFlip = i("mirrorFlip"),
                version = s("version"), wifiName = s("wifiName"), sdCard = i("sdDevStatus")?.let { it > 0 },
            )
        }
    }
}

/**
 * Splits a TCP byte stream into [V720Packet]s. Feed whatever the socket returned; complete packets come out.
 * A header announcing more than [V720.MAX_PAYLOAD] bytes means we lost sync: [feed] throws so the caller reconnects.
 */
class V720StreamDecoder {
    private var buf = ByteArray(16 * 1024)
    private var len = 0

    fun feed(chunk: ByteArray, count: Int = chunk.size): List<V720Packet> {
        if (len + count > buf.size) buf = buf.copyOf(maxOf(buf.size * 2, len + count))
        chunk.copyInto(buf, len, 0, count)
        len += count
        val out = mutableListOf<V720Packet>()
        var pos = 0
        while (len - pos >= V720.HEADER_SIZE) {
            val h = V720Header.decode(buf, pos)
            if (h.payloadLength < 0 || h.payloadLength > V720.MAX_PAYLOAD) throw V720ProtocolException("Bad V720 packet length ${h.payloadLength}")
            val total = V720.HEADER_SIZE + h.payloadLength
            if (len - pos < total) break
            out += V720Packet(h.cmd, buf.copyOfRange(pos + V720.HEADER_SIZE, pos + total), h.msgFlag, h.dealFlag, h.forwardId, h.pkgId)
            pos += total
        }
        if (pos > 0) { buf.copyInto(buf, 0, pos, len); len -= pos }
        return out
    }
}

class V720ProtocolException(message: String) : Exception(message)

/**
 * Rebuilds JPEG frames from `cmd 1` packets. Two framings exist:
 *  - AP mode (TCP, msgFlag 0, from the capture): first packet starts with `FFD8`; the last one ends with
 *    `FFD9` + 5-byte trailer `00 <u32 LE frame size>`, and frame size == bytes received minus the trailer.
 *  - STA/UDP data channel (`v720_sta.py`): msgFlag 250 HEAD / 251 BODY / 252 END (END carries the same 5-byte
 *    trailer) or 255 FINISH (a whole frame in one packet).
 * Packets lost mid-frame make the frame invalid; it is dropped and the next `FFD8`/HEAD resynchronises.
 */
class V720FrameAssembler(private val maxFrameBytes: Int = 2 * 1024 * 1024) {
    private var buf = ByteArray(64 * 1024)
    private var len = 0
    private var inFrame = false

    /** Returns a complete JPEG when [packet] finishes one, else null. Non-JPEG packets are ignored. */
    fun accept(packet: V720Packet): ByteArray? {
        if (packet.cmd != V720.CMD_JPEG) return null
        val p = packet.payload
        return when (packet.msgFlag) {
            V720.FLAG_HEAD -> { reset(); inFrame = true; append(p); null }
            V720.FLAG_BODY -> { if (inFrame) append(p); null }
            V720.FLAG_END -> if (!inFrame) null else { append(p); finishWithTrailer(strict = false) }
            V720.FLAG_FINISH -> { reset(); jpegSlice(p, 0, p.size) }
            else -> {
                if (p.size >= 2 && p[0] == FF && p[1] == SOI) { reset(); inFrame = true }
                if (!inFrame) return null
                append(p)
                if (hasTrailer()) finishWithTrailer(strict = true) else finishOnEoi()
            }
        }
    }

    private fun reset() { len = 0; inFrame = false }

    /**
     * Fallback when the size trailer check fails: the frame is complete if it ends in FFD9 (at the end of the data, or
     * right before a 5-byte trailer), as in intx82 a9_live.py. A trailer declaring MORE bytes than received means packets
     * were lost mid-frame, so that case is not emitted.
     */
    private fun finishOnEoi(): ByteArray? {
        if (!inFrame) return null
        val body = len - V720.JPEG_TRAILER
        val end = when {
            len >= V720.JPEG_TRAILER + 2 && buf[len - 7] == FF && buf[len - 6] == EOI && le32(buf, len - 4) <= body.toLong() -> body
            len >= 2 && buf[len - 2] == FF && buf[len - 1] == EOI -> len
            else -> return null
        }
        val frame = jpegSlice(buf, 0, end)
        reset()
        return frame
    }

    private fun append(p: ByteArray) {
        if (len + p.size > maxFrameBytes) { reset(); return }
        if (len + p.size > buf.size) buf = buf.copyOf(maxOf(buf.size * 2, len + p.size))
        p.copyInto(buf, len)
        len += p.size
    }

    /** `… FF D9 00 <size LE>` with size == bytes before the trailer. */
    private fun hasTrailer(): Boolean {
        if (len < V720.JPEG_TRAILER + 4) return false
        val size = le32(buf, len - 4)
        return size == (len - V720.JPEG_TRAILER).toLong() && buf[len - 7] == FF && buf[len - 6] == EOI
    }

    private fun finishWithTrailer(strict: Boolean): ByteArray? {
        val body = len - V720.JPEG_TRAILER
        val frame = if (body > 0) jpegSlice(buf, 0, body) else null
        reset()
        return if (strict && frame == null) null else frame
    }

    private fun jpegSlice(b: ByteArray, from: Int, to: Int): ByteArray? {
        var soi = -1
        for (i in from until to - 1) if (b[i] == FF && b[i + 1] == SOI) { soi = i; break }
        if (soi < 0) return null
        var eoi = -1
        for (i in to - 2 downTo soi + 2) if (b[i] == FF && b[i + 1] == EOI) { eoi = i; break }
        if (eoi < 0) return null
        return b.copyOfRange(soi, eoi + 2)
    }

    private companion object {
        const val FF = 0xFF.toByte()
        const val SOI = 0xD8.toByte()
        const val EOI = 0xD9.toByte()
    }
}

/** Audio payload of a `cmd 4` packet: raw G.711 A-law (8 kHz mono); STA FINISH packets carry the 5-byte trailer. */
fun v720AudioPayload(packet: V720Packet): ByteArray? {
    if (packet.cmd != V720.CMD_G711) return null
    val p = packet.payload
    return if (packet.msgFlag == V720.FLAG_FINISH) p.copyOfRange(0, (p.size - V720.JPEG_TRAILER).coerceAtLeast(0)) else p
}

/** ITU-T G.711 A-law → 16-bit linear PCM. */
object ALaw {
    const val SAMPLE_RATE = 8_000

    private val table = ShortArray(256) { decodeSample(it).toShort() }

    fun decodeSample(alaw: Int): Int {
        val a = (alaw and 0xFF) xor 0x55
        val seg = (a and 0x70) shr 4
        var t = (a and 0x0F) shl 4
        t = when (seg) { 0 -> t + 8; 1 -> t + 0x108; else -> (t + 0x108) shl (seg - 1) }
        return if (a and 0x80 != 0) t else -t
    }

    fun decode(alaw: ByteArray): ShortArray = ShortArray(alaw.size) { table[alaw[it].toInt() and 0xFF] }
}

internal fun le32(b: ByteArray, o: Int): Long =
    (b[o].toLong() and 0xFF) or ((b[o + 1].toLong() and 0xFF) shl 8) or ((b[o + 2].toLong() and 0xFF) shl 16) or ((b[o + 3].toLong() and 0xFF) shl 24)

internal fun le16(b: ByteArray, o: Int): Int = (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)

internal fun putLe32(b: ByteArray, o: Int, v: Long) {
    b[o] = (v and 0xFF).toByte(); b[o + 1] = ((v shr 8) and 0xFF).toByte()
    b[o + 2] = ((v shr 16) and 0xFF).toByte(); b[o + 3] = ((v shr 24) and 0xFF).toByte()
}
