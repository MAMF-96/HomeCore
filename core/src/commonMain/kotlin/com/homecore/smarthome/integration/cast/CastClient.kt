package com.homecore.smarthome.integration.cast

import com.homecore.smarthome.integration.net.TcpConnection
import io.ktor.utils.io.readByteArray
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** A framed CASTV2 connection (TLS in production, in-memory in tests). */
interface CastChannel {
    suspend fun send(frame: ByteArray)
    /** The next message body (without its length prefix), or null when the peer closed. */
    suspend fun receive(): ByteArray?
    fun close()
}

class TlsCastChannel(private val conn: TcpConnection) : CastChannel {
    override suspend fun send(frame: ByteArray) { conn.output.writeFully(frame); conn.output.flush() }
    override suspend fun receive(): ByteArray? {
        val head = try { conn.input.readByteArray(4) } catch (e: Exception) { if (conn.input.isClosedForRead) return null else throw e }
        val n = CastProtocol.frameLength(head)
        return conn.input.readByteArray(n)
    }
    override fun close() = conn.close()
}

/** Everything a Cast receiver reports, merged from RECEIVER_STATUS and MEDIA_STATUS. */
data class CastState(
    val volumeLevel: Double? = null,
    val muted: Boolean? = null,
    val standby: Boolean = false,
    val appId: String? = null,
    val appName: String? = null,
    val statusText: String? = null,
    val sessionId: String? = null,
    val transportId: String? = null,
    val mediaSessionId: Int? = null,
    val playerState: String? = null,
    val currentTime: Double? = null,
    val duration: Double? = null,
    val contentId: String? = null,
    val contentType: String? = null,
    val title: String? = null,
    val artist: String? = null,
    val album: String? = null,
    val imageUrl: String? = null,
    val idleReason: String? = null,
    /** Monotonic count of status messages, so observers can tell an update from a repeat. */
    val revision: Long = 0,
)

/**
 * CASTV2 sender: virtual connections, heartbeat, receiver and media namespaces over a [CastChannel].
 * Call [readLoop] in one coroutine and [heartbeat] in another; both end by throwing or returning when the link is gone.
 */
class CastClient(private val channel: CastChannel, private val commandTimeoutMs: Long = 10_000) {
    private val _state = MutableStateFlow(CastState())
    val state: StateFlow<CastState> = _state.asStateFlow()
    private val sendLock = Mutex()
    private var requestId = 0
    private val connectedTransports = HashSet<String>()
    private val rxSinceLastBeat = MutableStateFlow(0L)
    private val closed = CompletableDeferred<Unit>()

    private fun nextId(): Int = ++requestId

    suspend fun send(m: CastMessage) = sendLock.withLock { channel.send(CastProtocol.frame(m)) }

    /** Opens the virtual connection to the receiver and asks for its status. */
    suspend fun open() {
        send(CastProtocol.connect(CastProtocol.RECEIVER))
        send(CastProtocol.getStatus(nextId()))
    }

    /** Reads and handles messages until the peer closes (returns) or the link breaks (throws). */
    suspend fun readLoop() {
        while (true) {
            val body = channel.receive() ?: break
            rxSinceLastBeat.update { it + 1 }
            handle(CastProtocol.decode(body))
        }
        closed.complete(Unit)
    }

    /** Sends PING every [intervalMs]; throws when [maxMissed] intervals pass without any message from the device. */
    suspend fun heartbeat(intervalMs: Long = 5_000, maxMissed: Int = 3) {
        var missed = 0
        var seen = rxSinceLastBeat.value
        while (true) {
            send(CastProtocol.ping())
            delay(intervalMs)
            val now = rxSinceLastBeat.value
            if (now == seen) { if (++missed >= maxMissed) throw CastProtocolException("The Cast device stopped answering") } else missed = 0
            seen = now
        }
    }

    private suspend fun handle(m: CastMessage) {
        val o = CastProtocol.parseJson(m) ?: return
        when (m.namespace) {
            CastProtocol.NS_HEARTBEAT -> if (o.type() == "PING") send(CastProtocol.pong())
            CastProtocol.NS_CONNECTION -> if (o.type() == "CLOSE") {
                connectedTransports.remove(m.sourceId)
                if (m.sourceId != CastProtocol.RECEIVER) _state.update { s -> if (s.transportId == m.sourceId) s.clearMedia() else s }
            }
            CastProtocol.NS_RECEIVER -> if (o.type() == "RECEIVER_STATUS") onReceiverStatus(o)
            CastProtocol.NS_MEDIA -> when (o.type()) {
                "MEDIA_STATUS" -> onMediaStatus(o)
                "INVALID_REQUEST", "LOAD_FAILED", "LOAD_CANCELLED", "INVALID_PLAYER_STATE" -> _state.update { it.copy(revision = it.revision + 1) }
            }
        }
    }

    private suspend fun onReceiverStatus(o: JsonObject) {
        val r = CastProtocol.parseReceiverStatus(o) ?: return
        val prevTransport = _state.value.transportId
        _state.update { s ->
            val withApp = if (r.app == null) s.clearMedia().copy(appId = null, appName = null, statusText = null, sessionId = null, transportId = null)
            else s.copy(appId = r.app.appId, appName = r.app.displayName, statusText = r.app.statusText, sessionId = r.app.sessionId, transportId = r.app.transportId)
            withApp.copy(volumeLevel = r.volumeLevel ?: s.volumeLevel, muted = r.muted ?: s.muted, standby = r.standby ?: false, revision = s.revision + 1)
        }
        val transport = r.app?.transportId
        if (transport != null && transport != prevTransport) {
            _state.update { it.clearMedia().copy(transportId = transport) }
            ensureTransport(transport)
            send(CastProtocol.mediaGetStatus(nextId(), transport))
        }
    }

    private fun onMediaStatus(o: JsonObject) {
        val s = CastProtocol.parseMediaStatus(o).firstOrNull()
        _state.update { cur ->
            if (s == null) cur.copy(revision = cur.revision + 1)
            else cur.copy(
                mediaSessionId = s.mediaSessionId, playerState = s.playerState, currentTime = s.currentTime ?: cur.currentTime,
                duration = s.duration ?: cur.duration, contentId = s.contentId ?: cur.contentId, contentType = s.contentType ?: cur.contentType,
                title = s.title ?: cur.title, artist = s.artist ?: cur.artist, album = s.album ?: cur.album, imageUrl = s.imageUrl ?: cur.imageUrl,
                idleReason = s.idleReason, volumeLevel = s.volumeLevel ?: cur.volumeLevel, muted = s.muted ?: cur.muted, revision = cur.revision + 1,
            )
        }
    }

    private suspend fun ensureTransport(id: String) {
        if (connectedTransports.add(id)) send(CastProtocol.connect(id))
    }

    // ------------------------------------------------------------------ commands

    suspend fun setVolume(level: Double) = send(CastProtocol.setVolume(nextId(), level))
    suspend fun setMuted(muted: Boolean) = send(CastProtocol.setMuted(nextId(), muted))
    suspend fun refresh() = send(CastProtocol.getStatus(nextId()))

    /** Quits the running app (Cast "turn off"). */
    suspend fun quitApp() {
        val session = _state.value.sessionId ?: return
        send(CastProtocol.stopApp(nextId(), session))
    }

    private suspend fun mediaCommand(type: String) {
        val s = _state.value
        val transport = s.transportId ?: throw CastProtocolException("Nothing is playing")
        val session = s.mediaSessionId ?: throw CastProtocolException("Nothing is playing")
        send(CastProtocol.mediaCommand(type, nextId(), transport, session))
    }

    suspend fun play() = mediaCommand("PLAY")
    suspend fun pause() = mediaCommand("PAUSE")
    suspend fun stop() = mediaCommand("STOP")
    suspend fun next() = mediaCommand("QUEUE_NEXT")
    suspend fun previous() = mediaCommand("QUEUE_PREV")

    suspend fun seek(seconds: Double) {
        val s = _state.value
        send(CastProtocol.seek(nextId(), s.transportId ?: throw CastProtocolException("Nothing is playing"), s.mediaSessionId ?: throw CastProtocolException("Nothing is playing"), seconds))
    }

    /** Plays [url] with the Default Media Receiver, launching it first when needed. */
    suspend fun playMedia(url: String, contentType: String, title: String? = null, imageUrl: String? = null) {
        if (_state.value.appId != CastProtocol.APP_DEFAULT_MEDIA || _state.value.transportId == null) {
            send(CastProtocol.launch(nextId(), CastProtocol.APP_DEFAULT_MEDIA))
            withTimeout(commandTimeoutMs) { _state.first { it.appId == CastProtocol.APP_DEFAULT_MEDIA && it.transportId != null } }
        }
        val transport = _state.value.transportId ?: throw CastProtocolException("The player did not start the media app")
        ensureTransport(transport)
        send(CastProtocol.load(nextId(), transport, url, contentType, title, imageUrl))
    }

    fun close() = channel.close()

    private fun CastState.clearMedia() = copy(
        mediaSessionId = null, playerState = null, currentTime = null, duration = null, contentId = null, contentType = null,
        title = null, artist = null, album = null, imageUrl = null, idleReason = null,
    )

    private fun JsonObject.type(): String? = (this["type"] as? JsonPrimitive)?.contentOrNull
}
