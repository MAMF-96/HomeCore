package com.homecore.server.assist

import com.homecore.smarthome.assist.AssistSystem
import com.homecore.smarthome.assist.WyomingClient
import com.homecore.smarthome.assist.WyomingCodec
import com.homecore.smarthome.assist.WyomingConnection
import com.homecore.smarthome.assist.WyomingEndpoint
import com.homecore.smarthome.assist.WyomingEvent
import com.homecore.smarthome.assist.WyomingException
import com.homecore.smarthome.assist.WyomingSource
import com.homecore.smarthome.assist.WyomingTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Wyoming over TCP (Whisper / Piper add-ons listen on 10300 / 10200). Hosts come only from the admin's Assist settings;
 * every read has a timeout, so a silent peer cannot hold a pipeline forever.
 */
class TcpWyomingTransport(private val connectTimeoutMs: Int = 5_000, private val readTimeoutMs: Int = 30_000) : WyomingTransport {
    override suspend fun connect(host: String, port: Int): WyomingConnection = withContext(Dispatchers.IO) {
        val socket = Socket()
        try {
            socket.connect(InetSocketAddress(host, port), connectTimeoutMs)
            socket.soTimeout = readTimeoutMs
        } catch (e: Exception) {
            runCatching { socket.close() }
            // The address stays in the log, not in what a client sees.
            log.warn("Wyoming connect to {}:{} failed: {}", host, port, e.javaClass.simpleName)
            throw WyomingException(SPEECH_UNAVAILABLE)
        }
        TcpConnection(socket)
    }

    private class TcpConnection(private val socket: Socket) : WyomingConnection {
        private val input = BufferedInputStream(socket.getInputStream())
        private val output = BufferedOutputStream(socket.getOutputStream())
        private val source = object : WyomingSource {
            override suspend fun readByte(): Int = input.read()
            override suspend fun readFully(n: Int): ByteArray {
                val out = ByteArray(n)
                var at = 0
                while (at < n) {
                    val r = input.read(out, at, n - at)
                    if (r < 0) throw WyomingException("Stream ended inside a frame")
                    at += r
                }
                return out
            }
        }

        override suspend fun send(event: WyomingEvent) = withContext(Dispatchers.IO) {
            output.write(WyomingCodec.encode(event))
            output.flush()
        }

        override suspend fun receive(): WyomingEvent? = withContext(Dispatchers.IO) {
            try {
                WyomingCodec.decode(source)
            } catch (e: java.net.SocketTimeoutException) {
                log.warn("Wyoming service did not answer in time")
                throw WyomingException(SPEECH_UNAVAILABLE)
            }
        }

        override fun close() { runCatching { socket.close() } }
    }
}

private val log = org.slf4j.LoggerFactory.getLogger("homecore.server.wyoming")

/** What clients are told when a speech service fails; the detail goes to the log. */
internal const val SPEECH_UNAVAILABLE = "The speech service is unavailable."

/** Keeps [AssistSystem.stt] / [AssistSystem.tts] in step with the admin's Wyoming endpoints. */
class WyomingWiring(private val assist: AssistSystem, private val transport: WyomingTransport = TcpWyomingTransport()) {
    private var job: Job? = null

    fun start(scope: CoroutineScope) {
        job?.cancel()
        job = scope.launch {
            var last: Pair<WyomingEndpoint?, WyomingEndpoint?>? = null
            assist.settings.collect { s ->
                val now = s.stt to s.tts
                if (now != last) {
                    last = now
                    assist.stt = s.stt?.let { WyomingClient(transport, it) }
                    assist.tts = s.tts?.let { WyomingClient(transport, it) }
                }
            }
        }
    }

    fun stop() { job?.cancel(); job = null }
}
