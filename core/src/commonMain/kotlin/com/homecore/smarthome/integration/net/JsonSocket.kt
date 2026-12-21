package com.homecore.smarthome.integration.net

import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.withTimeout

/** Largest text message a JSON WebSocket peer may send (Z-Wave and Matter state dumps are big). */
const val MAX_WS_MESSAGE_BYTES = 8 * 1024 * 1024

class JsonSocketException(message: String) : Exception(message)

/**
 * A text-message WebSocket to a device service (zwave-js-server, python-matter-server). Tests plug in a scripted one; production
 * uses [KtorJsonSocketFactory].
 */
interface JsonSocket {
    suspend fun send(text: String)

    /** The next text message, or null once the peer closed the connection. */
    suspend fun receive(): String?

    suspend fun close()
}

fun interface JsonSocketFactory {
    /** Opens [url] (`ws://` or `wss://`) within [timeoutMs]. */
    suspend fun open(url: String, timeoutMs: Long): JsonSocket
}

/** WebSocket client on a Ktor [HttpClient] (the WebSockets plugin is added to a derived client; the shared engine is left alone). */
class KtorJsonSocketFactory(client: HttpClient) : JsonSocketFactory {
    private val ws: HttpClient = client.config { install(WebSockets) { maxFrameSize = MAX_WS_MESSAGE_BYTES.toLong() } }

    override suspend fun open(url: String, timeoutMs: Long): JsonSocket {
        require(url.startsWith("ws://") || url.startsWith("wss://")) { "WebSocket URL must start with ws:// or wss://" }
        val session = withTimeout(timeoutMs) { ws.webSocketSession(url) }
        return KtorJsonSocket(session)
    }
}

private class KtorJsonSocket(private val session: DefaultClientWebSocketSession) : JsonSocket {
    override suspend fun send(text: String) {
        if (text.length > MAX_WS_MESSAGE_BYTES) throw JsonSocketException("Message too large")
        session.send(Frame.Text(text))
    }

    override suspend fun receive(): String? {
        while (true) {
            val frame = session.incoming.receiveCatching().getOrNull() ?: return null
            when (frame) {
                is Frame.Text -> {
                    val text = frame.readText()
                    if (text.length > MAX_WS_MESSAGE_BYTES) throw JsonSocketException("Message larger than $MAX_WS_MESSAGE_BYTES bytes")
                    return text
                }
                is Frame.Close -> return null
                is Frame.Ping, is Frame.Pong -> continue
                else -> throw JsonSocketException("Binary WebSocket frames are not supported")
            }
        }
    }

    override suspend fun close() {
        runCatching { session.close(CloseReason(CloseReason.Codes.NORMAL, "closed")) }
    }
}
