package com.homecore.smarthome.integration.mqtt

import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.Socket
import io.ktor.network.sockets.aSocket
import io.ktor.network.sockets.openReadChannel
import io.ktor.network.sockets.openWriteChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.readByte
import io.ktor.utils.io.readByteArray
import io.ktor.utils.io.writeByteArray
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout

data class MqttMessage(val topic: String, val payload: String, val retained: Boolean)

/**
 * Pure MQTT 3.1.1 packet encoding/decoding (no I/O), so it is unit-testable on every target.
 * Only what a home hub needs: CONNECT, SUBSCRIBE, QoS 0/1 PUBLISH in, QoS 0 PUBLISH out, PING.
 */
object MqttCodec {
    const val CONNACK = 0x20
    const val PUBLISH = 0x30
    const val PUBACK = 0x40
    const val SUBACK = 0x90
    const val PINGRESP = 0xD0

    fun connect(clientId: String, username: String?, password: String?, keepAliveSec: Int): ByteArray {
        var flags = 0x02 // clean session
        if (!username.isNullOrEmpty()) flags = flags or 0x80
        // MQTT-3.1.2-22: a password is only allowed together with a username.
        val sendPassword = !username.isNullOrEmpty() && !password.isNullOrEmpty()
        if (sendPassword) flags = flags or 0x40
        val body = buildList<Byte> {
            addAll(str("MQTT")); add(4); add(flags.toByte())
            add((keepAliveSec shr 8).toByte()); add(keepAliveSec.toByte())
            addAll(str(clientId))
            if (!username.isNullOrEmpty()) addAll(str(username))
            if (sendPassword) addAll(str(password!!))
        }
        return packet(0x10, body)
    }

    fun subscribe(packetId: Int, topics: List<String>): ByteArray {
        val body = buildList<Byte> {
            add((packetId shr 8).toByte()); add(packetId.toByte())
            topics.forEach { addAll(str(it)); add(0) }
        }
        return packet(0x82, body)
    }

    fun publish(topic: String, payload: String, retain: Boolean): ByteArray =
        packet(PUBLISH or (if (retain) 1 else 0), str(topic) + payload.encodeToByteArray().toList())

    fun pubAck(packetId: Int): ByteArray = byteArrayOf(PUBACK.toByte(), 2, (packetId shr 8).toByte(), packetId.toByte())

    val PING: ByteArray = byteArrayOf(0xC0.toByte(), 0)
    val DISCONNECT: ByteArray = byteArrayOf(0xE0.toByte(), 0)

    /** Decodes the body of an incoming PUBLISH. Returns the message and, for QoS 1, the id to acknowledge. */
    fun decodePublish(header: Int, body: ByteArray): Pair<MqttMessage, Int?> {
        val topicLen = ((body[0].toInt() and 0xFF) shl 8) or (body[1].toInt() and 0xFF)
        val topic = body.decodeToString(2, 2 + topicLen)
        val qos = (header shr 1) and 3
        var offset = 2 + topicLen
        var id: Int? = null
        if (qos > 0) {
            id = ((body[offset].toInt() and 0xFF) shl 8) or (body[offset + 1].toInt() and 0xFF); offset += 2
        }
        return MqttMessage(topic, body.decodeToString(offset, body.size), retained = header and 1 == 1) to id
    }

    fun encodeLength(len: Int): List<Byte> {
        var x = len
        val out = mutableListOf<Byte>()
        do {
            var b = x % 128; x /= 128
            if (x > 0) b = b or 0x80
            out += b.toByte()
        } while (x > 0)
        return out
    }

    private fun str(s: String): List<Byte> {
        val b = s.encodeToByteArray()
        return listOf((b.size shr 8).toByte(), b.size.toByte()) + b.toList()
    }

    private fun packet(type: Int, body: List<Byte>): ByteArray =
        (listOf(type.toByte()) + encodeLength(body.size) + body).toByteArray()

    /** MQTT topic filter matching with `+` and `#`. */
    fun matches(filter: String, topic: String): Boolean {
        val f = filter.split('/')
        val t = topic.split('/')
        for (i in f.indices) {
            if (f[i] == "#") return true
            if (i >= t.size) return false
            if (f[i] != "+" && f[i] != t[i]) return false
        }
        return f.size == t.size
    }
}

/** Minimal coroutine MQTT client over a raw TCP socket (ktor-network works on JVM, Android and iOS). */
class MqttClient(
    private val host: String,
    private val port: Int,
    private val clientId: String,
    private val username: String?,
    private val password: String?,
    private val keepAliveSec: Int = 30,
) {
    private val _messages = MutableSharedFlow<MqttMessage>(extraBufferCapacity = 512)
    val messages: SharedFlow<MqttMessage> = _messages

    private var scope: CoroutineScope? = null
    private var selector: SelectorManager? = null
    private var socket: Socket? = null
    private var output: ByteWriteChannel? = null
    private val writeLock = Mutex()
    private val pingLock = Mutex()
    private var nextId = 1
    private var pong: CompletableDeferred<Unit>? = null
    private val closed = CompletableDeferred<Throwable?>()

    /** Completes when the connection drops (with the cause) so callers can reconnect. */
    suspend fun awaitClosed(): Throwable? = closed.await()

    suspend fun connect(parent: CoroutineScope) {
        val sel = SelectorManager(Dispatchers.IO).also { selector = it }
        val s = withTimeout(5_000) { aSocket(sel).tcp().connect(host, port) }
        socket = s
        val input = s.openReadChannel()
        output = s.openWriteChannel(autoFlush = false)
        write(MqttCodec.connect(clientId, username, password, keepAliveSec))
        val (type, body) = withTimeout(5_000) { readPacket(input) }
        require(type and 0xF0 == MqttCodec.CONNACK) { "Unexpected reply from broker" }
        val code = body.getOrNull(1)?.toInt() ?: -1
        if (code != 0) throw IllegalStateException(
            when (code) { 4 -> "Bad username or password"; 5 -> "Not authorised"; 2 -> "Client id rejected"; else -> "Broker refused ($code)" }
        )
        val job = Job(parent.coroutineContext[Job])
        val sc = CoroutineScope(parent.coroutineContext + job).also { scope = it }
        sc.launch {
            val cause = runCatching {
                while (isActive) {
                    val (h, b) = readPacket(input)
                    when (h and 0xF0) {
                        MqttCodec.PUBLISH -> {
                            val (msg, id) = MqttCodec.decodePublish(h, b)
                            if (id != null) write(MqttCodec.pubAck(id))
                            _messages.emit(msg)
                        }
                        MqttCodec.PINGRESP -> pong?.complete(Unit)
                        else -> Unit // SUBACK / PUBACK: fire-and-forget
                    }
                }
            }.exceptionOrNull()
            closed.complete(cause ?: IllegalStateException("Connection closed"))
            sc.cancel()
        }
        sc.launch {
            while (isActive) {
                delay(keepAliveSec * 1000L / 2)
                runCatching { ping() }.onFailure { closed.complete(it); sc.cancel() }
            }
        }
    }

    suspend fun subscribe(vararg topics: String) {
        if (topics.isEmpty()) return
        write(MqttCodec.subscribe(nextId++.also { if (nextId > 65_000) nextId = 1 }, topics.toList()))
    }

    suspend fun publish(topic: String, payload: String, retain: Boolean = false) =
        write(MqttCodec.publish(topic, payload, retain))

    /** Round-trip time of a PINGREQ in ms. */
    suspend fun ping(): Long = pingLock.withLock {
        val d = CompletableDeferred<Unit>().also { pong = it }
        val t0 = com.homecore.smarthome.platform.currentTimeMillis()
        write(MqttCodec.PING)
        withTimeout(5_000) { d.await() }
        com.homecore.smarthome.platform.currentTimeMillis() - t0
    }

    suspend fun close() {
        runCatching { write(MqttCodec.DISCONNECT) }
        scope?.cancel()
        runCatching { socket?.close() }
        runCatching { selector?.close() }
        closed.complete(null)
    }

    private suspend fun write(bytes: ByteArray) = writeLock.withLock {
        val out = output ?: error("Not connected")
        out.writeByteArray(bytes)
        out.flush()
    }

    private suspend fun readPacket(input: ByteReadChannel): Pair<Int, ByteArray> {
        val header = input.readByte().toInt() and 0xFF
        var mult = 1
        var len = 0
        while (true) {
            val b = input.readByte().toInt() and 0xFF
            len += (b and 0x7F) * mult
            if (b and 0x80 == 0) break
            mult *= 128
        }
        return header to (if (len == 0) ByteArray(0) else input.readByteArray(len))
    }
}
