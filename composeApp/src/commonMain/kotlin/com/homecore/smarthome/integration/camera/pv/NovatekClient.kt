package com.homecore.smarthome.integration.camera.pv

import com.homecore.smarthome.integration.camera.runCatchingCancellable
import com.homecore.smarthome.integration.camera.withoutRedirects
import com.homecore.smarthome.integration.net.TcpConnection
import com.homecore.smarthome.integration.net.TcpConnector
import com.homecore.smarthome.media.MediaSaver
import com.homecore.smarthome.media.TempMediaFile
import com.homecore.smarthome.platform.currentTimeMillis
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeoutConfig
import io.ktor.client.plugins.timeout
import io.ktor.client.request.get
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.readRawBytes
import io.ktor.http.HttpHeaders
import io.ktor.http.isSuccess
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/** Opens a TCP connection; the returned connection owns (and closes) its connector. */
typealias NvtDialer = suspend (host: String, port: Int) -> TcpConnection

internal val defaultNvtDialer: NvtDialer = { host, port ->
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

sealed interface PvTransfer {
    data class Progress(val received: Long, val total: Long?) : PvTransfer
    /** The downloaded file, streamed into [temp]; the receiver owns it and must [TempMediaFile.delete] it. */
    class Done(val file: PvFile, val temp: TempMediaFile) : PvTransfer {
        fun readBytes(): ByteArray {
            val out = ByteArray(temp.size.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()); var at = 0
            temp.readAll { b, n -> b.copyInto(out, at, 0, n); at += n }
            return if (at == out.size) out else out.copyOf(at)
        }
    }
}

/**
 * HTTP client for one Novatek camera. Commands go out one at a time (the firmware's tiny web server mixes up
 * overlapping requests), each with a [timeoutMs] limit; redirects are never followed.
 */
class NovatekClient(
    private val http: HttpClient,
    val host: String,
    val port: Int = Nvt.HTTP_PORT,
    private val timeoutMs: Long = 3_000,
    private val onExchange: (String, String) -> Unit = { _, _ -> },
) {
    private val mutex = Mutex()
    val baseUrl: String = "http://$host" + if (port == 80) "" else ":$port"

    /** Raw reply body of `cmd` (no status check). */
    suspend fun raw(cmd: Int, par: Int? = null, str: String? = null): String = mutex.withLock {
        val q = Nvt.query(cmd, par, str)
        val body = withTimeout(timeoutMs + 500) {
            val r = http.withoutRedirects().get(baseUrl + q) {
                timeout { requestTimeoutMillis = timeoutMs; connectTimeoutMillis = timeoutMs; socketTimeoutMillis = timeoutMs }
            }
            if (!r.status.isSuccess()) throw NvtException("Camera answered HTTP ${r.status.value} to cmd $cmd")
            // File lists are GBK in the vendor app; names are ASCII in practice, so bytes → UTF-8 is enough.
            r.readRawBytes().decodeToString()
        }
        onExchange(q, body)
        body
    }

    /** Sends `cmd` and parses the reply; a negative `<Status>` throws [NvtException]. */
    suspend fun cmd(cmd: Int, par: Int? = null, str: String? = null): NvtReply {
        val r = Nvt.parseReply(raw(cmd, par, str))
        if (!r.ok) throw NvtException("Camera refused cmd $cmd (status ${r.status})", r.status)
        return r
    }

    private suspend fun value(cmd: Int): Long? = cmd(cmd).value

    // ---- typed wrappers
    suspend fun firmware(): String = Nvt.parseReply(raw(Nvt.CMD_FIRMWARE)).string ?: throw NvtException("No firmware string")
    suspend fun heartbeat() { cmd(Nvt.CMD_HEARTBEAT) }
    suspend fun battery(): Int? = value(Nvt.CMD_BATTERY)?.toInt()
    suspend fun freeSpace(): Long? = value(Nvt.CMD_FREE_SPACE)
    suspend fun totalSpace(): Long? = value(Nvt.CMD_TOTAL_SPACE)
    /** True when the card is full (`cmd=2009` value 0). */
    suspend fun sdFull(): Boolean = value(Nvt.CMD_SD_FULL) == 0L
    suspend fun settings(): Map<Int, Int> = Nvt.parseSettings(raw(Nvt.CMD_ALL_SETTINGS))
    suspend fun recording(): Boolean = value(Nvt.CMD_RECORD_STATE)?.toInt() == Nvt.RECORD_STATE_RECORDING
    suspend fun recordSeconds(): Long? = value(Nvt.CMD_RECORD_TIME)
    suspend fun setRecording(on: Boolean) { cmd(Nvt.CMD_RECORD, if (on) 1 else 0) }
    suspend fun setMode(mode: Int) { cmd(Nvt.CMD_MODE, mode) }
    /** Photo mode → capture → back to movie mode, as the vendor app does. */
    suspend fun takePhoto() {
        setMode(Nvt.MODE_PHOTO)
        try { cmd(Nvt.CMD_CAPTURE) } finally { runCatchingCancellable { setMode(Nvt.MODE_MOVIE) } }
    }
    /** Inverted on the wire: `par=0` = microphone on. */
    suspend fun setMic(on: Boolean) { cmd(Nvt.CMD_MIC, if (on) 0 else 1) }
    suspend fun setResolution(index: Int) { cmd(Nvt.CMD_RESOLUTION, index) }
    suspend fun setFps(index: Int) { cmd(Nvt.CMD_FPS, index) }
    /** Inverted on the wire: `par=0` = show the date stamp. */
    suspend fun setDatestamp(on: Boolean) { cmd(Nvt.CMD_DATESTAMP, if (on) 0 else 1) }
    /** Inverted on the wire: `par=0` = start motion detection. */
    suspend fun setMotion(on: Boolean) { cmd(Nvt.CMD_MOTION, if (on) 0 else 1) }
    suspend fun setDateTime(year: Int, month: Int, day: Int, hour: Int, minute: Int, second: Int) {
        cmd(Nvt.CMD_SET_DATE, str = Nvt.dateStr(year, month, day))
        cmd(Nvt.CMD_SET_TIME, str = Nvt.timeStr(hour, minute, second))
    }
    suspend fun formatSd() { cmd(Nvt.CMD_FORMAT, 1) }
    suspend fun listFiles(): List<PvFile> = Nvt.parseFileList(raw(Nvt.CMD_FILE_LIST))
    suspend fun deleteFile(file: PvFile) { cmd(Nvt.CMD_DELETE, str = file.path) }
    /** Changes the camera's Wi-Fi passphrase (≥ 8 chars) and restarts its Wi-Fi: the connection drops. */
    suspend fun setWifiPassword(password: String) {
        require(password.length >= 8) { "Wi-Fi password needs at least 8 characters" }
        cmd(Nvt.CMD_WIFI_PASSWORD, str = password)
        runCatchingCancellable { cmd(Nvt.CMD_WIFI_RESTART) }
    }

    fun fileUrl(file: PvFile): String = baseUrl + file.httpPath
    /** Novatek-standard thumbnail (`<file-url>?custom=1&cmd=4001`): defined but unused by the vendor app, so unverified. */
    fun thumbnailUrl(file: PvFile): String = fileUrl(file) + "?custom=1&cmd=${Nvt.CMD_THUMBNAIL}"

    suspend fun thumbnail(file: PvFile): ByteArray? = runCatchingCancellable {
        withTimeoutOrNull(timeoutMs + 1_000) {
            val r = http.withoutRedirects().get(thumbnailUrl(file)) { timeout { requestTimeoutMillis = timeoutMs; connectTimeoutMillis = timeoutMs } }
            if (!r.status.isSuccess()) null else r.readRawBytes().takeIf { it.size > 3 && it[0] == 0xFF.toByte() && it[1] == 0xD8.toByte() }
        }
    }.getOrNull()

    /** Streams one SD file into a temp file (plain GET with Content-Length, as the vendor app). */
    fun download(file: PvFile, maxBytes: Long = MAX_FILE): Flow<PvTransfer> = pvHttpDownload(http, fileUrl(file), file, timeoutMs, maxBytes)

    /**
     * Pushed notifications from TCP [eventPort] (default 3333). Reconnects with backoff (1 s → 30 s) until the collector
     * is cancelled; [onConnected] reports the socket state.
     */
    fun events(eventPort: Int = Nvt.EVENT_PORT, dial: NvtDialer = defaultNvtDialer, onConnected: (Boolean) -> Unit = {}): Flow<NvtEvent> = flow {
        var failures = 0
        while (true) {
            try {
                val c = withTimeout(5_000) { dial(host, eventPort) }
                try {
                    onConnected(true); failures = 0
                    val dec = NvtEventDecoder()
                    val buf = ByteArray(2048)
                    while (true) {
                        val n = c.input.readAvailable(buf, 0, buf.size)
                        if (n < 0) break
                        if (n == 0) { if (c.input.isClosedForRead) break else continue }
                        dec.feed(buf.decodeToString(0, n)).forEach { emit(it) }
                    }
                } finally {
                    onConnected(false); c.close()
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Throwable) {
                failures++
            }
            delay((1_000L shl failures.coerceIn(0, 5)).coerceAtMost(30_000))
        }
    }

    companion object {
        /** Upper bound for one downloaded file (1080p MOV segments are ≈ 100–150 MB / 10 min). */
        const val MAX_FILE = 4L * 1024 * 1024 * 1024
    }
}

/** GETs [url] into a temp file: emits progress, then [PvTransfer.Done]. A short body (vs Content-Length) fails. */
internal fun pvHttpDownload(http: HttpClient, url: String, file: PvFile, timeoutMs: Long, maxBytes: Long = NovatekClient.MAX_FILE): Flow<PvTransfer> = flow {
    val temp = MediaSaver.newTempFile()
    try {
        var got = 0L
        var total: Long? = null
        http.withoutRedirects().prepareGet(url) {
            timeout { requestTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS; connectTimeoutMillis = timeoutMs; socketTimeoutMillis = 15_000 }
        }.execute { r ->
            if (!r.status.isSuccess()) throw NvtException("Camera answered HTTP ${r.status.value} for ${file.name}")
            total = r.headers[HttpHeaders.ContentLength]?.toLongOrNull() ?: file.size.takeIf { it > 0 }
            emit(PvTransfer.Progress(0, total))
            val ch = r.bodyAsChannel()
            val buf = ByteArray(64 * 1024)
            var lastEmit = 0L
            while (true) {
                val n = ch.readAvailable(buf, 0, buf.size)
                if (n < 0) break
                if (n == 0) { if (ch.isClosedForRead) break else continue }
                if (got + n > maxBytes) throw NvtException("File too large")
                temp.append(buf, 0, n); got += n
                val now = currentTimeMillis()
                if (now - lastEmit > 200) { lastEmit = now; emit(PvTransfer.Progress(got, total)) }
            }
        }
        total?.let { if (got < it) throw NvtException("Download cut off at $got of $it bytes") }
        emit(PvTransfer.Progress(got, total))
        emit(PvTransfer.Done(file.copy(size = got), temp))
    } catch (e: Throwable) {
        temp.delete(); throw e
    }
}
