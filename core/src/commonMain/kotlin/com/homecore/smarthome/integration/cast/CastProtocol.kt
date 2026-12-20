package com.homecore.smarthome.integration.cast

import com.homecore.smarthome.integration.arr
import com.homecore.smarthome.integration.bool
import com.homecore.smarthome.integration.num
import com.homecore.smarthome.integration.obj
import com.homecore.smarthome.integration.str
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Thrown for malformed or over-limit CASTV2 data. */
class CastProtocolException(message: String) : Exception(message)

/** A CASTV2 `CastMessage` (protobuf, proto2). [payloadUtf8] carries the JSON of all namespaces used here. */
data class CastMessage(
    val sourceId: String,
    val destinationId: String,
    val namespace: String,
    val payloadUtf8: String? = null,
    val payloadBinary: ByteArray? = null,
) {
    override fun equals(other: Any?) = other is CastMessage && sourceId == other.sourceId && destinationId == other.destinationId &&
        namespace == other.namespace && payloadUtf8 == other.payloadUtf8 && (payloadBinary contentEquals other.payloadBinary)
    override fun hashCode() = listOf(sourceId, destinationId, namespace, payloadUtf8).hashCode() * 31 + (payloadBinary?.contentHashCode() ?: 0)
}

/**
 * Minimal protobuf for CASTV2: varints, length-delimited fields, and a 4-byte big-endian length prefix per message
 * (docs/INTEGRATIONS.md). Bounded: frames over [MAX_FRAME] bytes and strings over the frame are rejected.
 */
object CastProtocol {
    const val MAX_FRAME = 131_072
    const val SENDER = "sender-0"
    const val RECEIVER = "receiver-0"
    const val NS_CONNECTION = "urn:x-cast:com.google.cast.tp.connection"
    const val NS_HEARTBEAT = "urn:x-cast:com.google.cast.tp.heartbeat"
    const val NS_RECEIVER = "urn:x-cast:com.google.cast.receiver"
    const val NS_MEDIA = "urn:x-cast:com.google.cast.media"
    /** The Default Media Receiver. */
    const val APP_DEFAULT_MEDIA = "CC1AD845"
    private val json = Json { ignoreUnknownKeys = true }

    // ------------------------------------------------------------------ protobuf

    fun encode(m: CastMessage): ByteArray {
        val out = ByteSink()
        out.varintField(1, 0)                       // protocol_version CASTV2_1_0
        out.stringField(2, m.sourceId)
        out.stringField(3, m.destinationId)
        out.stringField(4, m.namespace)
        if (m.payloadBinary != null) {
            out.varintField(5, 1)
            out.bytesField(7, m.payloadBinary)
        } else {
            out.varintField(5, 0)
            out.stringField(6, m.payloadUtf8 ?: "")
        }
        return out.toByteArray()
    }

    /** [encode] plus the 4-byte big-endian length prefix of the wire format. */
    fun frame(m: CastMessage): ByteArray {
        val body = encode(m)
        if (body.size > MAX_FRAME) throw CastProtocolException("Message too large")
        return byteArrayOf((body.size ushr 24).toByte(), (body.size ushr 16).toByte(), (body.size ushr 8).toByte(), body.size.toByte()) + body
    }

    /** Length of the next frame from its 4-byte prefix, validated against [MAX_FRAME]. */
    fun frameLength(prefix: ByteArray): Int {
        if (prefix.size < 4) throw CastProtocolException("Short frame header")
        val n = ((prefix[0].toInt() and 0xFF) shl 24) or ((prefix[1].toInt() and 0xFF) shl 16) or ((prefix[2].toInt() and 0xFF) shl 8) or (prefix[3].toInt() and 0xFF)
        if (n < 0 || n > MAX_FRAME) throw CastProtocolException("Frame of $n bytes refused")
        return n
    }

    fun decode(bytes: ByteArray): CastMessage {
        var source: String? = null; var dest: String? = null; var ns: String? = null
        var utf8: String? = null; var binary: ByteArray? = null
        var i = 0
        fun varint(): Long {
            var shift = 0; var result = 0L
            while (true) {
                if (i >= bytes.size || shift > 63) throw CastProtocolException("Truncated varint")
                val b = bytes[i++].toInt() and 0xFF
                result = result or ((b and 0x7F).toLong() shl shift)
                if (b and 0x80 == 0) return result
                shift += 7
            }
        }
        while (i < bytes.size) {
            val tag = varint()
            val field = (tag ushr 3).toInt()
            when (val wire = (tag and 7).toInt()) {
                0 -> varint()
                1 -> { if (i + 8 > bytes.size) throw CastProtocolException("Truncated field"); i += 8 }
                5 -> { if (i + 4 > bytes.size) throw CastProtocolException("Truncated field"); i += 4 }
                2 -> {
                    val len = varint()
                    if (len < 0 || len > bytes.size - i) throw CastProtocolException("Field longer than the message")
                    val data = bytes.copyOfRange(i, i + len.toInt()); i += len.toInt()
                    when (field) {
                        2 -> source = data.decodeToString()
                        3 -> dest = data.decodeToString()
                        4 -> ns = data.decodeToString()
                        6 -> utf8 = data.decodeToString()
                        7 -> binary = data
                    }
                }
                else -> throw CastProtocolException("Unsupported wire type $wire")
            }
        }
        return CastMessage(source ?: throw CastProtocolException("No source_id"), dest ?: throw CastProtocolException("No destination_id"), ns ?: throw CastProtocolException("No namespace"), utf8, binary)
    }

    private class ByteSink {
        private var buf = ByteArray(128)
        private var n = 0
        private fun ensure(extra: Int) { if (n + extra > buf.size) buf = buf.copyOf(maxOf(buf.size * 2, n + extra)) }
        fun byte(b: Int) { ensure(1); buf[n++] = b.toByte() }
        fun varint(v: Long) { var x = v; while (x and 0x7F.inv().toLong() != 0L) { byte(((x and 0x7F) or 0x80).toInt()); x = x ushr 7 }; byte(x.toInt()) }
        fun varintField(field: Int, v: Long) { varint((field.toLong() shl 3) or 0); varint(v) }
        fun bytesField(field: Int, data: ByteArray) { varint((field.toLong() shl 3) or 2); varint(data.size.toLong()); ensure(data.size); data.copyInto(buf, n); n += data.size }
        fun stringField(field: Int, s: String) = bytesField(field, s.encodeToByteArray())
        fun toByteArray() = buf.copyOf(n)
    }

    // ------------------------------------------------------------------ JSON payloads

    fun json(vararg pairs: Pair<String, Any?>): String = buildJsonObject {
        for ((k, v) in pairs) when (v) {
            null -> Unit
            is Boolean -> put(k, v); is Int -> put(k, v); is Long -> put(k, v); is Double -> put(k, v)
            is String -> put(k, v); is JsonObject -> put(k, v)
            else -> put(k, v.toString())
        }
    }.toString()

    fun connect(dest: String) = CastMessage(SENDER, dest, NS_CONNECTION, """{"type":"CONNECT"}""")
    fun close(dest: String) = CastMessage(SENDER, dest, NS_CONNECTION, """{"type":"CLOSE"}""")
    fun ping() = CastMessage(SENDER, RECEIVER, NS_HEARTBEAT, """{"type":"PING"}""")
    fun pong() = CastMessage(SENDER, RECEIVER, NS_HEARTBEAT, """{"type":"PONG"}""")
    fun getStatus(requestId: Int) = CastMessage(SENDER, RECEIVER, NS_RECEIVER, json("type" to "GET_STATUS", "requestId" to requestId))
    fun launch(requestId: Int, appId: String) = CastMessage(SENDER, RECEIVER, NS_RECEIVER, json("type" to "LAUNCH", "requestId" to requestId, "appId" to appId))
    fun stopApp(requestId: Int, sessionId: String) = CastMessage(SENDER, RECEIVER, NS_RECEIVER, json("type" to "STOP", "requestId" to requestId, "sessionId" to sessionId))
    fun setVolume(requestId: Int, level: Double) = CastMessage(SENDER, RECEIVER, NS_RECEIVER,
        buildJsonObject { put("type", "SET_VOLUME"); put("requestId", requestId); put("volume", buildJsonObject { put("level", level.coerceIn(0.0, 1.0)) }) }.toString())
    fun setMuted(requestId: Int, muted: Boolean) = CastMessage(SENDER, RECEIVER, NS_RECEIVER,
        buildJsonObject { put("type", "SET_VOLUME"); put("requestId", requestId); put("volume", buildJsonObject { put("muted", muted) }) }.toString())

    fun mediaGetStatus(requestId: Int, transportId: String) = CastMessage(SENDER, transportId, NS_MEDIA, json("type" to "GET_STATUS", "requestId" to requestId))
    fun mediaCommand(type: String, requestId: Int, transportId: String, mediaSessionId: Int) =
        CastMessage(SENDER, transportId, NS_MEDIA, json("type" to type, "requestId" to requestId, "mediaSessionId" to mediaSessionId))
    fun seek(requestId: Int, transportId: String, mediaSessionId: Int, seconds: Double) =
        CastMessage(SENDER, transportId, NS_MEDIA, json("type" to "SEEK", "requestId" to requestId, "mediaSessionId" to mediaSessionId, "currentTime" to seconds))

    fun load(requestId: Int, transportId: String, url: String, contentType: String, title: String? = null, imageUrl: String? = null, autoplay: Boolean = true, streamType: String = "BUFFERED"): CastMessage {
        val media = buildJsonObject {
            put("contentId", url); put("streamType", streamType); put("contentType", contentType)
            if (title != null || imageUrl != null) put("metadata", buildJsonObject {
                put("metadataType", 0)
                title?.let { put("title", it) }
                imageUrl?.let { u -> put("images", kotlinx.serialization.json.JsonArray(listOf(buildJsonObject { put("url", u) }))) }
            })
        }
        return CastMessage(SENDER, transportId, NS_MEDIA, buildJsonObject {
            put("type", "LOAD"); put("requestId", requestId); put("media", media); put("autoplay", autoplay); put("currentTime", 0)
        }.toString())
    }

    // ------------------------------------------------------------------ status parsing

    class AppInfo(val appId: String, val displayName: String?, val sessionId: String?, val transportId: String?, val statusText: String?)
    class ReceiverStatus(val app: AppInfo?, val volumeLevel: Double?, val muted: Boolean?, val standby: Boolean?)

    class MediaStatus(
        val mediaSessionId: Int, val playerState: String, val currentTime: Double?, val duration: Double?, val contentId: String?,
        val contentType: String?, val title: String?, val artist: String?, val album: String?, val imageUrl: String?, val idleReason: String?,
        val volumeLevel: Double?, val muted: Boolean?,
    )

    fun parseJson(m: CastMessage): JsonObject? = m.payloadUtf8?.let { try { json.parseToJsonElement(it) as? JsonObject } catch (e: Exception) { null } }

    fun parseReceiverStatus(o: JsonObject): ReceiverStatus? {
        val s = o.obj("status") ?: return null
        val app = s.arr("applications")?.firstOrNull()?.let { it as? JsonObject }?.let {
            AppInfo(it.str("appId") ?: return@let null, it.str("displayName"), it.str("sessionId"), it.str("transportId"), it.str("statusText"))
        }
        val v = s.obj("volume")
        return ReceiverStatus(app, v?.num("level"), v?.bool("muted"), s.bool("isStandBy"))
    }

    fun parseMediaStatus(o: JsonObject): List<MediaStatus> = o.arr("status")?.filterIsInstance<JsonObject>()?.map { s ->
        val media = s.obj("media")
        val md = media?.obj("metadata")
        MediaStatus(
            mediaSessionId = s.num("mediaSessionId")?.toInt() ?: 0, playerState = s.str("playerState") ?: "IDLE",
            currentTime = s.num("currentTime"), duration = media?.num("duration"), contentId = media?.str("contentId"),
            contentType = media?.str("contentType"), title = md?.str("title"), artist = md?.str("artist") ?: md?.str("albumArtist"),
            album = md?.str("albumName"), imageUrl = md?.arr("images")?.firstOrNull()?.let { it as? JsonObject }?.str("url"),
            idleReason = s.str("idleReason"), volumeLevel = s.obj("volume")?.num("level"), muted = s.obj("volume")?.bool("muted"),
        )
    }.orEmpty()

    /** Best guess of a MIME type for `play_media`: an explicit `type/subtype` wins, then the URL extension, then [mediaType]. */
    fun guessContentType(url: String, mediaType: String?): String {
        if (mediaType != null && '/' in mediaType) return mediaType
        val ext = url.substringBefore('?').substringAfterLast('.', "").lowercase()
        return when (ext) {
            "mp3" -> "audio/mpeg"; "m4a", "aac" -> "audio/mp4"; "wav" -> "audio/wav"; "flac" -> "audio/flac"; "ogg", "oga" -> "audio/ogg"
            "mp4", "m4v" -> "video/mp4"; "webm" -> "video/webm"; "mkv" -> "video/x-matroska"
            "m3u8" -> "application/x-mpegURL"; "mpd" -> "application/dash+xml"
            "jpg", "jpeg" -> "image/jpeg"; "png" -> "image/png"; "gif" -> "image/gif"; "webp" -> "image/webp"
            else -> if (mediaType == "music" || mediaType == "audio") "audio/mpeg" else "video/mp4"
        }
    }
}
