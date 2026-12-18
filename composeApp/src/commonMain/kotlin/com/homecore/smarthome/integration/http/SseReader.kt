package com.homecore.smarthome.integration.http

import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.aSocket
import io.ktor.network.sockets.openReadChannel
import io.ktor.network.sockets.openWriteChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readByteArray
import io.ktor.utils.io.readUTF8Line
import io.ktor.utils.io.writeStringUtf8
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withTimeout
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * Server-Sent Events over a raw socket. ESPHome's event source answers with neither Content-Length
 * nor chunked encoding on a keep-alive connection, which some HTTP client engines read as an empty body.
 * Handles both plain and chunked streams. Calls [onEvent] with (event, data) for every message.
 */
@OptIn(ExperimentalEncodingApi::class)
suspend fun readServerSentEvents(
    host: String, port: Int, path: String, user: String?, password: String?,
    onOpen: () -> Unit, onEvent: suspend (String, String) -> Unit,
) {
    val selector = SelectorManager(Dispatchers.IO)
    val socket = try {
        withTimeout(5_000) { aSocket(selector).tcp().connect(host, port) }
    } catch (e: Throwable) {
        selector.close(); throw e
    }
    try {
        val out = socket.openWriteChannel(autoFlush = true)
        val input = socket.openReadChannel()
        val auth = if (!user.isNullOrBlank()) "Authorization: Basic ${Base64.encode("$user:${password.orEmpty()}".encodeToByteArray())}\r\n" else ""
        out.writeStringUtf8("GET $path HTTP/1.1\r\nHost: $host\r\nAccept: text/event-stream\r\nCache-Control: no-cache\r\n$auth\r\n")
        val status = withTimeout(5_000) { input.readUTF8Line() } ?: error("No reply")
        val code = status.split(' ').getOrNull(1)?.toIntOrNull() ?: error("Bad reply")
        if (code == 401) error("Wrong username or password")
        if (code !in 200..299) error("HTTP $code — is web_server enabled?")
        var chunked = false
        while (true) {
            val h = input.readUTF8Line() ?: error("Closed")
            if (h.isEmpty()) break
            if (h.lowercase().startsWith("transfer-encoding:") && "chunked" in h.lowercase()) chunked = true
        }
        onOpen()
        var event = "message"
        val handleLine: suspend (String) -> Unit = { line ->
            when {
                line.startsWith("event:") -> event = line.removePrefix("event:").trim()
                line.startsWith("data:") -> { onEvent(event, line.removePrefix("data:").trim()); }
                line.isEmpty() -> event = "message"
            }
        }
        if (!chunked) {
            while (true) handleLine(input.readUTF8Line() ?: break)
        } else {
            val buf = StringBuilder()
            while (true) {
                val size = (input.readUTF8Line() ?: break).substringBefore(';').trim().toIntOrNull(16) ?: break
                if (size == 0) break
                buf.append(readExact(input, size).decodeToString())
                input.readUTF8Line() // CRLF after chunk
                while (true) {
                    val nl = buf.indexOf('\n'); if (nl < 0) break
                    val line = buf.substring(0, nl).trimEnd('\r'); buf.deleteRange(0, nl + 1)
                    handleLine(line)
                }
            }
        }
        error("Event stream closed")
    } finally {
        runCatching { socket.close() }
        runCatching { selector.close() }
    }
}

private suspend fun readExact(ch: ByteReadChannel, n: Int): ByteArray = ch.readByteArray(n)
