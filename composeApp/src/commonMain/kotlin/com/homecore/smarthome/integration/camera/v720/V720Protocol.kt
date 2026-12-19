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
    /** SD-card file data (`P2P_UDP_CMD_AVI`): msgFlag 240, dealFlag 155, forwardId = devId[0..8], 4096-byte chunks. */
    const val CMD_AVI = 7
    /** XML payload (`P2P_UDP_CMD_XML`): the SD-card catalogue that follows a 403 reply. */
    const val CMD_XML = 8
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
    const val CODE_SDCARD_STATUS = 218
    /** `{code:209, sdCardReco:0|1}`: stop/start continuous recording to the camera's SD card (fake_server.md table). */
    const val CODE_SD_RECORD = 209

    // SD-card playback (cmd_udp.py CODE_SDCARD_*), sent as plain JSON (not inside a 502 wrapper). Reply code = request + 1.
    const val CODE_SD_DATE_LIST = 400
    const val CODE_SD_DATE_LIST_RSP = 401
    const val CODE_SD_CONFIG = 402
    const val CODE_SD_CONFIG_RSP = 403
    const val CODE_SD_MEDIA_INFO = 404
    const val CODE_SD_MEDIA_INFO_RSP = 405
    const val CODE_SD_START_STREAM = 406
    const val CODE_SD_START_STREAM_RSP = 407
    const val CODE_SD_STOP_STREAM = 408
    const val CODE_SD_STOP_STREAM_RSP = 409
    const val CODE_SD_STREAM_END = 411
    const val STATUS_OK = 200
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
    /** `502/{code:218}`: camera answers `content {code:218, sdDevStatus}` (as the vendor app does before opening the SD list). */
    fun sdStatus(target: String) = apCommand(buildJsonObject { put("code", V720.CODE_SDCARD_STATUS); put("devTarget", target) })
    /** `502/{code:209, sdCardReco}`: camera-side continuous recording to SD on/off. Documented for MQTT (STA); unverified in AP mode. */
    fun sdRecord(target: String, on: Boolean) = apCommand(buildJsonObject {
        put("code", V720.CODE_SD_RECORD); put("devTarget", target); put("sdCardReco", if (on) 1 else 0)
    })

    // SD-card playback, byte-for-byte as the vendor app sends them in live-tcp.pcapng (intx82's Python sends `devTarget`
    // instead of `target`; the camera answers both, it does not check the target in AP mode).
    fun sdDateList(target: String) = json(buildJsonObject { put("code", V720.CODE_SD_DATE_LIST); put("target", target) })
    fun sdConfig(target: String, date: Int) = json(buildJsonObject { put("code", V720.CODE_SD_CONFIG); put("date", date); put("target", target) })
    fun sdMediaInfo(target: String, f: V720SdFile) = sdFileRequest(V720.CODE_SD_MEDIA_INFO, target, f)
    fun sdStartStream(target: String, f: V720SdFile) = sdFileRequest(V720.CODE_SD_START_STREAM, target, f)
    fun sdStopStream(target: String) = json(buildJsonObject { put("code", V720.CODE_SD_STOP_STREAM); put("target", target) })

    private fun sdFileRequest(code: Int, target: String, f: V720SdFile) = json(buildJsonObject {
        put("code", code); put("date", f.date); put("hours", f.hour); put("minute", f.minute); put("target", target)
    })
}

/**
 * One recording on the camera's SD card: `/YYYYMMDD/HH/MM.avi`, one file per minute (camera-side name `YYYYMMDDHHMM`).
 * [size] is only known after a 404 media-info request.
 */
data class V720SdFile(val date: Int, val hour: Int, val minute: Int, val size: Long? = null) {
    val path: String get() = "/$date/${pad2(hour)}/${pad2(minute)}.avi"
    val name: String get() = "$date${pad2(hour)}${pad2(minute)}"
    /** "2023-02-02". */
    val dateLabel: String get() = date.toString().let { if (it.length == 8) "${it.substring(0, 4)}-${it.substring(4, 6)}-${it.substring(6)}" else it }
    val timeLabel: String get() = "${pad2(hour)}:${pad2(minute)}"
}

private fun pad2(v: Int) = v.toString().padStart(2, '0')

/** Parsers for the SD-card replies (`v720_ap.py` sdcard_datelist / filename_list / avi_file_info). */
object V720Sd {
    /** 401 reply `{"status":200,"dateNum":5,"dates":[20230123,…]}` → dates, newest first. */
    fun parseDates(reply: JsonObject): List<Int> {
        val arr = reply["dates"] as? kotlinx.serialization.json.JsonArray ?: return emptyList()
        return arr.mapNotNull { (it as? JsonPrimitive)?.content?.trim()?.toIntOrNull() }.distinct().sortedDescending()
    }

    private val catalogueRe = Regex("<catalogue\\b[^>]*>")
    private val optionRe = Regex("<option\\b([^>]*)/?>")
    private fun attr(attrs: String, name: String): String? = Regex("\\b$name\\s*=\\s*\"([^\"]*)\"").find(attrs)?.groupValues?.get(1)

    /**
     * The cmd-8 XML that follows a 403 reply:
     * `<video><catalogue date="20230202" hNumb="3"><option hours="14" minBin="4194302"/>…</catalogue></video>`.
     * Bit m of the unsigned 64-bit `minBin` = a recording exists for minute m of that hour (`_parse_get_filenames`).
     * Returns files newest first.
     */
    fun parseCatalogue(xml: String, fallbackDate: Int? = null): List<V720SdFile> {
        val cat = catalogueRe.find(xml)
        val date = cat?.let { attr(it.value, "date")?.trim()?.toIntOrNull() } ?: fallbackDate ?: return emptyList()
        val out = mutableListOf<V720SdFile>()
        for (m in optionRe.findAll(xml)) {
            val hour = attr(m.groupValues[1], "hours")?.trim()?.toIntOrNull() ?: continue
            val bits = attr(m.groupValues[1], "minBin")?.trim()?.toULongOrNull() ?: continue
            for (minute in 0 until 64) if ((bits shr minute) and 1uL == 1uL) out += V720SdFile(date, hour, minute)
        }
        return out.distinct().sortedWith(compareByDescending<V720SdFile> { it.hour }.thenByDescending { it.minute })
    }

    /** 405 reply `{"status":200,…,"fileSize":11521908,"fileName":"202302021421"}`; size -1 / missing = no such file. */
    fun parseFileSize(reply: JsonObject): Long? =
        (reply["fileSize"] as? JsonPrimitive)?.content?.trim()?.toLongOrNull()?.takeIf { it > 0 }

    fun status(reply: JsonObject): Int? = (reply["status"] as? JsonPrimitive)?.content?.trim()?.toIntOrNull()
}

/** What the camera's base-info (502 / content code 4) reply tells us. */
data class V720BaseInfo(
    val irLed: Boolean?,
    val battery: Int?,
    val mirrorFlip: Int?,
    val version: String?,
    val wifiName: String?,
    val sdCard: Boolean?,
    /** `sdCardReco`: camera records continuously to SD (1) or not (0); only some firmwares report it. */
    val sdRecording: Boolean? = null,
) {
    companion object {
        fun parse(content: JsonObject): V720BaseInfo {
            fun i(k: String) = (content[k] as? JsonPrimitive)?.content?.trim()?.toIntOrNull()
            fun s(k: String) = (content[k] as? JsonPrimitive)?.content?.trim()?.ifEmpty { null }
            return V720BaseInfo(
                irLed = i("IrLed")?.let { it != 0 }, battery = i("devPower"), mirrorFlip = i("mirrorFlip"),
                version = s("version"), wifiName = s("wifiName"), sdCard = i("sdDevStatus")?.let { it > 0 },
                sdRecording = i("sdCardReco")?.let { it != 0 },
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
