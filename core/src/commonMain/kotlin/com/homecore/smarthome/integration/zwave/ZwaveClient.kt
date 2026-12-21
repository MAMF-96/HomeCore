package com.homecore.smarthome.integration.zwave

import com.homecore.smarthome.integration.bool
import com.homecore.smarthome.integration.net.JsonSocket
import com.homecore.smarthome.integration.str
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlin.concurrent.Volatile
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * Request / response over one zwave-js-server socket. [pump] must run in its own coroutine: it reads every message, completes
 * the matching request, and queues events on [events] in arrival order. Results never wait on events: when the [events] queue
 * is full the event is dropped and [takeDropped] reports it, so the consumer resynchronises the whole network instead of the
 * pump blocking (a handler that awaits a request while the queue is full would otherwise deadlock). When the socket closes,
 * [events] closes and pending requests fail.
 */
class ZwaveClient(private val socket: JsonSocket, private val requestTimeoutMs: Long = 20_000) {
    val events = Channel<JsonObject>(capacity = EVENT_QUEUE)

    @Volatile private var dropped = false

    /** True once (then reset) when events were dropped because the queue was full; the caller should resync. */
    fun takeDropped(): Boolean = dropped.also { dropped = false }

    private val lock = Mutex()
    private val pending = HashMap<String, CompletableDeferred<JsonObject>>()
    private var seq = 0L

    suspend fun pump() {
        try {
            while (true) {
                val text = socket.receive() ?: break
                val msg = ZwaveProtocol.parse(text)
                when (msg.str("type")) {
                    "result" -> {
                        val id = msg.str("messageId") ?: continue
                        lock.withLock { pending.remove(id) }?.complete(msg)
                    }
                    "event" -> if (events.trySend(msg).isFailure && !events.isClosedForSend) dropped = true
                    else -> Unit
                }
            }
        } finally {
            lock.withLock {
                pending.values.forEach { it.completeExceptionally(ZwaveException("zwave-js-server connection closed")) }
                pending.clear()
            }
            events.close()
        }
    }

    /** Sends [command] and returns its `result` object. A failed result is a [ZwaveException] carrying the server's error text. */
    suspend fun request(command: String, fields: Map<String, JsonElement> = emptyMap()): JsonObject {
        val id = lock.withLock { (++seq).toString() }
        val reply = CompletableDeferred<JsonObject>()
        lock.withLock { pending[id] = reply }
        try {
            socket.send(ZwaveProtocol.command(id, command, fields))
            val msg = try {
                withTimeout(requestTimeoutMs) { reply.await() }
            } catch (e: TimeoutCancellationException) {
                throw ZwaveException("zwave-js-server did not answer $command in time")
            }
            if (msg.bool("success") != true) {
                val code = msg.str("errorCode") ?: "error"
                val detail = msg.str("zwaveErrorMessage") ?: msg.str("error").orEmpty()
                throw ZwaveException("$command failed: $code${if (detail.isNotBlank()) " ($detail)" else ""}")
            }
            return (msg["result"] as? JsonObject) ?: JsonObject(emptyMap())
        } finally {
            lock.withLock { pending.remove(id) }
        }
    }

    companion object {
        const val EVENT_QUEUE = 512
    }
}
