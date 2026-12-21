package com.homecore.smarthome.integration.matter

import com.homecore.smarthome.integration.net.JsonSocket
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
 * Request / answer over one python-matter-server socket, as [ZwaveClient] does for zwave-js-server: [pump] runs in its own
 * coroutine, completes answers by `message_id`, and queues events on [events] in arrival order.
 */
class MatterClient(private val socket: JsonSocket, private val requestTimeoutMs: Long = 30_000) {
    val events = Channel<JsonObject>(capacity = EVENT_QUEUE)

    @Volatile private var dropped = false

    /** True once (then reset) when events were dropped because the queue was full; the caller should re-read the fabric. */
    fun takeDropped(): Boolean = dropped.also { dropped = false }

    private val lock = Mutex()
    private val pending = HashMap<String, CompletableDeferred<MatterProtocol.Answer>>()
    private var seq = 0L

    suspend fun pump() {
        try {
            while (true) {
                val text = socket.receive() ?: break
                val msg = MatterProtocol.parse(text)
                if (msg.containsKey("event")) {
                    // Never block the pump on a full queue: answers must keep flowing. A dropped event means "resync".
                    if (events.trySend(msg).isFailure && !events.isClosedForSend) dropped = true
                } else if (msg.containsKey("message_id")) {
                    val answer = MatterProtocol.answer(msg)
                    val id = answer.messageId ?: continue
                    lock.withLock { pending.remove(id) }?.complete(answer)
                }
            }
        } finally {
            lock.withLock {
                pending.values.forEach { it.completeExceptionally(MatterException("python-matter-server connection closed")) }
                pending.clear()
            }
            events.close()
        }
    }

    /** Sends [command] with [args] and returns its result. A server error is a [MatterException] with the server's text. */
    suspend fun request(command: String, args: Map<String, JsonElement> = emptyMap(), timeoutMs: Long = requestTimeoutMs): JsonElement? {
        val id = lock.withLock { (++seq).toString() }
        val reply = CompletableDeferred<MatterProtocol.Answer>()
        lock.withLock { pending[id] = reply }
        try {
            socket.send(MatterProtocol.request(id, command, args))
            val answer = try {
                withTimeout(timeoutMs) { reply.await() }
            } catch (e: TimeoutCancellationException) {
                throw MatterException("python-matter-server did not answer $command in time")
            }
            answer.error?.let { throw MatterException("$command failed: $it") }
            return answer.result
        } finally {
            lock.withLock { pending.remove(id) }
        }
    }

    companion object {
        const val EVENT_QUEUE = 512
    }
}
