package com.homecore.smarthome.integration.net

import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.ByteWriteChannel

/** An open raw TCP connection. [output] is not auto-flushed: call `flush()` after writing. */
interface TcpConnection {
    val input: ByteReadChannel
    val output: ByteWriteChannel
    fun close()
}

/**
 * Opens raw TCP connections (MQTT, ESPHome SSE, LAN port probes). Backed by ktor-network on
 * Android, iOS and Desktop. Browsers cannot open raw sockets, so the web actual throws
 * [UnsupportedOperationException] — the web app talks to a Home Assistant / HomeCore Hub backend instead.
 * One connector owns one selector: [close] it when done (closing it does not close open connections' sockets).
 */
expect class TcpConnector() {
    suspend fun connect(host: String, port: Int): TcpConnection
    fun close()
}

/** False on the web, where the Local Hub (raw MQTT/TCP to devices) cannot run inside a browser. */
expect val platformSupportsLocalHub: Boolean

const val RAW_TCP_UNSUPPORTED_MESSAGE =
    "Browsers cannot open raw TCP sockets — use Home Assistant / HomeCore Hub backend or the desktop/mobile app as Local Hub"
