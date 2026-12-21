package com.homecore.smarthome.assist

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/** One Wyoming protocol event: a JSON header line, optional extra JSON data and an optional binary payload (audio). */
class WyomingEvent(val type: String, val data: JsonObject = JsonObject(emptyMap()), val payload: ByteArray? = null) {
    override fun toString() = "WyomingEvent($type, $data, payload=${payload?.size ?: 0})"
}

class WyomingException(message: String) : Exception(message)

/** Where the decoder reads from (a socket, a byte array in tests). */
interface WyomingSource {
    /** The next byte, or -1 at the end of the stream. */
    suspend fun readByte(): Int
    /** Exactly [n] bytes; throws at the end of the stream. */
    suspend fun readFully(n: Int): ByteArray
}

/**
 * Wyoming framing (rhasspy/wyoming): `{"type":…,"data_length":N,"payload_length":M,"version":…}\n`, then N bytes of
 * JSON data, then M bytes of payload. Small data may also be inline in the header (`"data":{…}`); both are read, inline
 * values are overridden by the data section, as in the reference implementation.
 */
object WyomingCodec {
    const val VERSION = "1.5.4"
    const val MAX_HEADER = 64 * 1024
    const val MAX_DATA = 1024 * 1024
    const val MAX_PAYLOAD = 16 * 1024 * 1024
    private val json = Json { ignoreUnknownKeys = true }

    fun encode(event: WyomingEvent): ByteArray {
        val data = if (event.data.isEmpty()) null else json.encodeToString(JsonObject.serializer(), event.data).encodeToByteArray()
        val header = buildJsonObject {
            put("type", event.type)
            put("version", VERSION)
            if (data != null) put("data_length", data.size)
            event.payload?.let { put("payload_length", it.size) }
        }
        val head = (json.encodeToString(JsonObject.serializer(), header) + "\n").encodeToByteArray()
        return head + (data ?: ByteArray(0)) + (event.payload ?: ByteArray(0))
    }

    /** Reads one event; null at a clean end of stream (before any header byte). */
    suspend fun decode(src: WyomingSource): WyomingEvent? {
        val line = ArrayList<Byte>(256)
        while (true) {
            val b = src.readByte()
            if (b < 0) {
                if (line.isEmpty()) return null
                throw WyomingException("Stream ended inside a header")
            }
            if (b == '\n'.code) break
            if (line.size >= MAX_HEADER) throw WyomingException("Header too long")
            line += b.toByte()
        }
        val header = runCatching { json.parseToJsonElement(line.toByteArray().decodeToString()).jsonObject }.getOrNull()
            ?: throw WyomingException("Malformed header")
        val type = (header["type"] as? JsonPrimitive)?.content ?: throw WyomingException("Header without type")
        val dataLen = (header["data_length"] as? JsonPrimitive)?.intOrNull ?: 0
        val payloadLen = (header["payload_length"] as? JsonPrimitive)?.intOrNull ?: 0
        if (dataLen !in 0..MAX_DATA || payloadLen !in 0..MAX_PAYLOAD) throw WyomingException("Frame too large")
        var data = header["data"] as? JsonObject ?: JsonObject(emptyMap())
        if (dataLen > 0) {
            val extra = runCatching { json.parseToJsonElement(src.readFully(dataLen).decodeToString()).jsonObject }.getOrNull()
                ?: throw WyomingException("Malformed data section")
            data = JsonObject(data + extra)
        }
        val payload = if (payloadLen > 0) src.readFully(payloadLen) else null
        return WyomingEvent(type, data, payload)
    }
}

/** A byte array as a [WyomingSource] (tests, buffered input). */
class ByteArraySource(private val bytes: ByteArray) : WyomingSource {
    private var pos = 0
    override suspend fun readByte(): Int = if (pos < bytes.size) bytes[pos++].toInt() and 0xFF else -1
    override suspend fun readFully(n: Int): ByteArray {
        if (pos + n > bytes.size) throw WyomingException("Stream ended inside a frame")
        return bytes.copyOfRange(pos, pos + n).also { pos += n }
    }
}

/** An open Wyoming connection. */
interface WyomingConnection {
    suspend fun send(event: WyomingEvent)
    /** The next event, or null when the peer closed the connection. */
    suspend fun receive(): WyomingEvent?
    fun close()
}

/** Opens Wyoming connections (TCP on the server). */
fun interface WyomingTransport {
    suspend fun connect(host: String, port: Int): WyomingConnection
}

/** PCM audio. */
class PcmAudio(val rate: Int, val width: Int, val channels: Int, val pcm: ByteArray) {
    /** As a RIFF/WAVE file. */
    fun toWav(): ByteArray {
        val out = ByteArray(44 + pcm.size)
        fun s(at: Int, v: String) = v.encodeToByteArray().copyInto(out, at)
        fun i32(at: Int, v: Int) { for (k in 0..3) out[at + k] = (v ushr (8 * k)).toByte() }
        fun i16(at: Int, v: Int) { out[at] = v.toByte(); out[at + 1] = (v ushr 8).toByte() }
        s(0, "RIFF"); i32(4, 36 + pcm.size); s(8, "WAVE"); s(12, "fmt "); i32(16, 16); i16(20, 1); i16(22, channels)
        i32(24, rate); i32(28, rate * width * channels); i16(32, width * channels); i16(34, width * 8); s(36, "data"); i32(40, pcm.size)
        pcm.copyInto(out, 44)
        return out
    }
}

/** Speech to text (Whisper over Wyoming on the server). */
interface SpeechToText {
    suspend fun transcribe(audio: PcmAudio, language: String?): String
}

/** Text to speech (Piper over Wyoming on the server). */
interface TextToSpeech {
    suspend fun synthesize(text: String, voice: String?, language: String?): PcmAudio
}

/** The Wyoming `transcribe` / `synthesize` exchanges on top of a [WyomingTransport]. */
class WyomingClient(private val transport: WyomingTransport, private val endpoint: WyomingEndpoint) : SpeechToText, TextToSpeech {

    override suspend fun transcribe(audio: PcmAudio, language: String?): String {
        val c = transport.connect(endpoint.host, endpoint.port)
        try {
            c.send(WyomingEvent("transcribe", buildJsonObject { (language ?: endpoint.language)?.let { put("language", it) } }))
            val fmt = buildJsonObject { put("rate", audio.rate); put("width", audio.width); put("channels", audio.channels) }
            c.send(WyomingEvent("audio-start", fmt))
            var at = 0
            val chunk = audio.rate * audio.width * audio.channels / 10 // 100 ms
            while (at < audio.pcm.size) {
                val end = minOf(audio.pcm.size, at + maxOf(chunk, 1024))
                c.send(WyomingEvent("audio-chunk", fmt, audio.pcm.copyOfRange(at, end)))
                at = end
            }
            c.send(WyomingEvent("audio-stop"))
            while (true) {
                val ev = c.receive() ?: throw WyomingException("Speech-to-text closed the connection")
                if (ev.type == "transcript") return (ev.data["text"] as? JsonPrimitive)?.content.orEmpty()
                if (ev.type == "error") throw WyomingException("Speech-to-text error: ${(ev.data["text"] as? JsonPrimitive)?.content}")
            }
        } finally { c.close() }
    }

    override suspend fun synthesize(text: String, voice: String?, language: String?): PcmAudio {
        val c = transport.connect(endpoint.host, endpoint.port)
        try {
            c.send(WyomingEvent("synthesize", buildJsonObject {
                put("text", text)
                val v = voice ?: endpoint.voice
                if (v != null || language != null) put("voice", buildJsonObject { v?.let { put("name", it) }; language?.let { put("language", it) } })
            }))
            var rate = 22050; var width = 2; var channels = 1
            val pcm = ArrayList<ByteArray>()
            var total = 0
            while (true) {
                val ev = c.receive() ?: throw WyomingException("Text-to-speech closed the connection")
                when (ev.type) {
                    "audio-start" -> {
                        rate = (ev.data["rate"] as? JsonPrimitive)?.intOrNull ?: rate
                        width = (ev.data["width"] as? JsonPrimitive)?.intOrNull ?: width
                        channels = (ev.data["channels"] as? JsonPrimitive)?.intOrNull ?: channels
                    }
                    "audio-chunk" -> ev.payload?.let {
                        total += it.size
                        if (total > WyomingCodec.MAX_PAYLOAD * 4) throw WyomingException("Audio too long")
                        pcm += it
                    }
                    "audio-stop" -> {
                        val all = ByteArray(total)
                        var p = 0
                        pcm.forEach { it.copyInto(all, p); p += it.size }
                        return PcmAudio(rate, width, channels, all)
                    }
                    "error" -> throw WyomingException("Text-to-speech error: ${(ev.data["text"] as? JsonPrimitive)?.content}")
                }
            }
        } finally { c.close() }
    }
}
