package com.homecore.smarthome.integration.camera.v720

import com.homecore.smarthome.debug.DebugLogger
import com.homecore.smarthome.debug.LogChannel
import com.homecore.smarthome.debug.LogDirection
import com.homecore.smarthome.integration.Integration
import com.homecore.smarthome.integration.camera.runCatchingCancellable
import com.homecore.smarthome.integration.deviceId
import com.homecore.smarthome.integration.int
import com.homecore.smarthome.integration.net.TcpConnection
import com.homecore.smarthome.integration.net.TcpConnector
import com.homecore.smarthome.integration.str
import com.homecore.smarthome.model.CameraAction
import com.homecore.smarthome.model.CameraStreamKind
import com.homecore.smarthome.model.DeviceCommand
import com.homecore.smarthome.model.DeviceType
import com.homecore.smarthome.model.IntegrationConfig
import com.homecore.smarthome.model.IntegrationHealth
import com.homecore.smarthome.model.Protocol
import com.homecore.smarthome.model.RepositorySource
import com.homecore.smarthome.model.RoomId
import com.homecore.smarthome.model.SmartDevice
import com.homecore.smarthome.model.normalizeV720DeviceId
import com.homecore.smarthome.platform.currentTimeMillis
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.writeByteArray
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject

/** Live media of one V720 camera. Collecting either flow makes the camera stream; no collectors = stream stopped. */
interface V720Stream {
    /** Complete JPEG frames (≈ 640×480, 10–15 fps). Hot, no replay; slow collectors drop frames. */
    val frames: SharedFlow<ByteArray>
    /** 16-bit PCM, 8 kHz mono, decoded from the camera's G.711 A-law microphone. */
    val audio: SharedFlow<ShortArray>
}

/**
 * Process-wide lookup from a CAMERA device id to its live V720 stream: [SmartDevice] is a flat serialisable
 * model, so the UI finds the in-process media here. Integrations register on start and unregister on stop.
 */
object V720Streams {
    private val streams = MutableStateFlow<Map<String, V720Stream>>(emptyMap())
    fun get(deviceId: String): V720Stream? = streams.value[deviceId]
    fun observe(deviceId: String): Flow<V720Stream?> = streams.map { it[deviceId] }.distinctUntilChanged()
    internal fun register(deviceId: String, s: V720Stream) = streams.update { it + (deviceId to s) }
    internal fun unregister(deviceId: String, s: V720Stream) = streams.update { if (it[deviceId] === s) it - deviceId else it }
}

/** Opens a TCP connection; the returned connection owns (and closes) its connector. */
typealias V720Dialer = suspend (host: String, port: Int) -> TcpConnection

private val defaultDialer: V720Dialer = { host, port ->
    val connector = TcpConnector()
    try {
        val c = connector.connect(host, port)
        object : TcpConnection by c {
            override fun close() { runCatching { c.close() }; runCatching { connector.close() } }
        }
    } catch (e: Throwable) {
        connector.close(); throw e
    }
}

/**
 * Experimental Naxclow V720 / A9 camera in AP mode (the phone/PC joins the camera's `Nax_<ID>` hotspot).
 *
 * Session, as in intx82/a9-v720 `v720_ap.py` and its real-camera capture, all on TCP [V720.PORT]:
 *  1. optional probe connection: `cmd 114` → `{"devId","devName","devModel","battery"}`;
 *  2. control connection: `cmd 115`, `{"code":501,…}` connect, `{"code":502,"content":{"code":4}}` base info;
 *  3. `{"code":502,"content":{"code":3}}` starts JPEG (`cmd 1`) + G.711 (`cmd 4`) on the same socket; `code 0` stops;
 *  4. heartbeat `cmd 100` every 5 s; the camera's own heartbeats are echoed.
 * Health is Online while the socket is up and the camera keeps talking.
 */
class V720Integration(
    override val config: IntegrationConfig,
    private val logger: DebugLogger,
    private val dial: V720Dialer = defaultDialer,
    private val heartbeatMs: Long = 5_000,
    private val silenceTimeoutMs: Long = 20_000,
) : Integration, V720Stream {

    private val _devices = MutableStateFlow<List<SmartDevice>>(emptyList())
    override val devices: StateFlow<List<SmartDevice>> = _devices.asStateFlow()
    private val _health = MutableStateFlow<IntegrationHealth>(IntegrationHealth.Stopped)
    override val health: StateFlow<IntegrationHealth> = _health.asStateFlow()

    private val _frames = MutableSharedFlow<ByteArray>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    override val frames: SharedFlow<ByteArray> = _frames.asSharedFlow()
    private val _audio = MutableSharedFlow<ShortArray>(extraBufferCapacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    override val audio: SharedFlow<ShortArray> = _audio.asSharedFlow()

    private val cameraDeviceId = config.deviceId("camera")
    private var job: Job? = null
    @kotlin.concurrent.Volatile private var session: Session? = null
    @kotlin.concurrent.Volatile private var lastRttMs: Long? = null

    override fun start(scope: CoroutineScope) {
        val old = job
        _health.value = IntegrationHealth.Connecting
        job = scope.launch {
            // Wait for the previous session to finish its own cleanup first, so its finally can't null the new session
            // or unregister the stream registry entry we are about to publish.
            old?.cancelAndJoin()
            V720Streams.register(cameraDeviceId, this@V720Integration)
            var failures = 0
            try {
                while (isActive) {
                    try {
                        runSession { failures = 0 }
                        error("Camera closed the connection")
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        failures++
                        session = null
                        _health.value = IntegrationHealth.Failed(e.message ?: e::class.simpleName ?: "error")
                        _devices.update { l -> l.map { it.copy(isOnline = false) } }
                        log(LogDirection.INFO, "${config.name}: ${e.message}")
                    }
                    delay((2_000L * (1 shl failures.coerceAtMost(4))).coerceAtMost(30_000))
                }
            } finally {
                session = null
                V720Streams.unregister(cameraDeviceId, this@V720Integration)
            }
        }
    }

    override suspend fun stop() {
        job?.cancelAndJoin(); job = null
        session = null
        V720Streams.unregister(cameraDeviceId, this)
        _health.value = IntegrationHealth.Stopped
    }

    override suspend fun send(device: SmartDevice, command: DeviceCommand): Result<Unit> = runCatchingCancellable {
        val action = command.cameraAction ?: throw UnsupportedOperationException("Only IR / flip / reboot are supported")
        val s = session ?: error("Camera offline")
        s.write(
            when (action) {
                CameraAction.IR_ON -> V720Messages.irLed(s.target, true)
                CameraAction.IR_OFF -> V720Messages.irLed(s.target, false)
                CameraAction.FLIP_ON -> V720Messages.flip(s.target, true)
                CameraAction.FLIP_OFF -> V720Messages.flip(s.target, false)
                CameraAction.REBOOT -> V720Messages.reboot(s.target)
            },
        )
        log(LogDirection.OUT, "${config.name}: $action")
        _devices.update { l -> l.map { d -> if (action == CameraAction.REBOOT) d.copy(isOnline = false) else d.copy(irLedOn = d.applyIr(action), imageFlipped = d.applyFlip(action)) } }
    }

    override suspend fun ping(): Result<Long> = runCatchingCancellable {
        session ?: error("Camera offline")
        lastRttMs ?: 0L
    }

    // ------------------------------------------------------------------ session

    private class Probe(val devId: String?, val name: String?, val model: String?, val battery: Int?)

    /** `cmd 114` on its own connection, as the reference client does. Best effort. */
    private suspend fun probe(): Probe? = withTimeoutOrNull(4_000) {
        val c = dial(config.host, config.port)
        try {
            c.output.writeByteArray(V720Messages.directMotion().encode()); c.output.flush()
            val dec = V720StreamDecoder()
            val buf = ByteArray(2048)
            var found: Probe? = null
            while (found == null) {
                val n = c.input.readAvailable(buf, 0, buf.size)
                if (n < 0) break
                found = dec.feed(buf, n).firstOrNull { it.cmd == V720.CMD_DIRECT_MOTION }?.json()
                    ?.let { j -> Probe(j.str("devId"), j.str("devName"), j.str("devModel"), j.int("battery")) }
            }
            found
        } finally {
            c.close()
        }
    }

    private inner class Session(private val conn: TcpConnection, @kotlin.concurrent.Volatile var target: String) {
        private val writeLock = Mutex()
        suspend fun write(p: V720Packet) = writeLock.withLock {
            conn.output.writeByteArray(p.encode()); conn.output.flush()
        }
    }

    private suspend fun runSession(onOnline: () -> Unit) {
        val configured = normalizeV720DeviceId(config.v720DeviceId).ifEmpty { null }
        val probe = runCatchingCancellable { probe() }.getOrNull()
        val target = configured ?: probe?.devId ?: V720.DEFAULT_TARGET
        val conn = withTimeout(6_000) { dial(config.host, config.port) }
        try {
            val s = Session(conn, target)
            coroutineScope {
                val clock = SessionClock()
                val answered = CompletableDeferred<Unit>()
                val assembler = V720FrameAssembler()
                var device = SmartDevice(
                    id = cameraDeviceId, name = config.name, nameAr = config.name, room = RoomId.OTHER, type = DeviceType.CAMERA,
                    isOnline = true, isOn = true, protocol = Protocol.WIFI, ipAddress = config.host,
                    streamUrl = "v720://${config.host}:${config.port}/$target", streamKind = CameraStreamKind.V720, hasAudio = true,
                    batteryPercent = probe?.battery, model = listOfNotNull(probe?.model, probe?.name).joinToString(" · ").ifEmpty { null },
                )

                fun handleJson(j: JsonObject) {
                    if (j.int("code") == V720.CODE_AP_CONNECT) {
                        j.str("target")?.takeIf { configured == null && s.target == V720.DEFAULT_TARGET && it.isNotBlank() }?.let { s.target = it }
                        answered.complete(Unit)
                    }
                    val content = j["content"] as? JsonObject ?: return
                    if (j.int("code") == V720.CODE_AP_COMMAND && content.int("code") == V720.CODE_BASE_INFO) {
                        val info = V720BaseInfo.parse(content)
                        device = device.copy(
                            irLedOn = info.irLed ?: device.irLedOn, batteryPercent = info.battery ?: device.batteryPercent,
                            imageFlipped = info.mirrorFlip?.let { it != 0 } ?: device.imageFlipped, firmwareVersion = info.version ?: device.firmwareVersion,
                            streamUrl = "v720://${config.host}:${config.port}/${s.target}",
                        )
                        _devices.value = listOf(device)
                        answered.complete(Unit)
                    }
                }

                val reader = launch {
                    val dec = V720StreamDecoder()
                    val buf = ByteArray(16 * 1024)
                    while (isActive) {
                        val n = conn.input.readAvailable(buf, 0, buf.size)
                        if (n < 0) break
                        if (n == 0) continue
                        clock.lastRx = currentTimeMillis()
                        for (p in dec.feed(buf, n)) when (p.cmd) {
                            V720.CMD_JPEG -> assembler.accept(p)?.let { _frames.tryEmit(it) }
                            V720.CMD_G711 -> v720AudioPayload(p)?.takeIf { it.isNotEmpty() }?.let { _audio.tryEmit(ALaw.decode(it)) }
                            V720.CMD_HEARTBEAT -> {
                                val sentAt = clock.heartbeatSentAt
                                if (sentAt > 0) { lastRttMs = currentTimeMillis() - sentAt; clock.heartbeatSentAt = 0 }
                                else s.write(V720Messages.heartbeat())
                            }
                            V720.CMD_JSON -> p.json()?.let(::handleJson)
                            V720.CMD_LIVE_MOTION -> answered.complete(Unit)
                            else -> Unit
                        }
                    }
                    error("Camera closed the connection")
                }

                val now = currentTimeMillis() / 1000
                s.write(V720Messages.liveMotion())
                s.write(V720Messages.connect(s.target, now))
                s.write(V720Messages.baseInfo(s.target, now))
                withTimeoutOrNull(8_000) { answered.await() } ?: error("No answer from a V720 camera at ${config.host}:${config.port}")
                if (_devices.value.isEmpty() || _devices.value.first().isOnline.not()) _devices.value = listOf(device)
                session = s
                _health.value = IntegrationHealth.Online
                onOnline()
                log(LogDirection.IN, "${config.name} online · V720 ${s.target}${device.firmwareVersion?.let { " fw $it" } ?: ""}")

                // Stream only while someone watches or listens.
                launch {
                    combine(_frames.subscriptionCount, _audio.subscriptionCount) { f, a -> f + a > 0 }
                        .distinctUntilChanged()
                        .collect { want ->
                            s.write(if (want) V720Messages.startLive(s.target) else V720Messages.stopLive(s.target))
                            log(LogDirection.OUT, "${config.name}: ${if (want) "start" else "stop"} live")
                        }
                }

                while (isActive && reader.isActive) {
                    delay(heartbeatMs)
                    if (currentTimeMillis() - clock.lastRx > silenceTimeoutMs) error("Camera stopped answering")
                    clock.heartbeatSentAt = currentTimeMillis()
                    s.write(V720Messages.heartbeat())
                }
                reader.join()
            }
        } finally {
            session = null
            conn.close()
        }
    }

    private fun log(dir: LogDirection, msg: String) = logger.log(LogChannel.SYSTEM, dir, msg, source = RepositorySource.LIVE)
}

/** Timestamps shared between a session's reader coroutine (writes RX time) and its heartbeat loop (writes send time). */
private class SessionClock {
    @kotlin.concurrent.Volatile var lastRx: Long = currentTimeMillis()
    @kotlin.concurrent.Volatile var heartbeatSentAt: Long = 0L
}

private fun SmartDevice.applyIr(a: CameraAction) = when (a) { CameraAction.IR_ON -> true; CameraAction.IR_OFF -> false; else -> irLedOn }
private fun SmartDevice.applyFlip(a: CameraAction) = when (a) { CameraAction.FLIP_ON -> true; CameraAction.FLIP_OFF -> false; else -> imageFlipped }
