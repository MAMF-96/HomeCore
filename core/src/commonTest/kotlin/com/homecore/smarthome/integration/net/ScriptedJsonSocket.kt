package com.homecore.smarthome.integration.net

import kotlinx.coroutines.channels.Channel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/**
 * A device-service socket for tests: [reply] answers every request the client sends (the answers are queued like network
 * messages); [push] injects an unsolicited message (an event). [sent] keeps what the client wrote, parsed.
 */
class ScriptedJsonSocket(
    greeting: String,
    private val reply: (JsonObject) -> List<String>,
) : JsonSocket {
    private val incoming = Channel<String>(Channel.UNLIMITED)
    val sent = mutableListOf<JsonObject>()

    init {
        incoming.trySend(greeting)
    }

    fun push(text: String) {
        incoming.trySend(text)
    }

    override suspend fun send(text: String) {
        val msg = Json.parseToJsonElement(text).jsonObject
        sent += msg
        reply(msg).forEach { incoming.trySend(it) }
    }

    override suspend fun receive(): String? = incoming.receiveCatching().getOrNull()

    override suspend fun close() {
        incoming.close()
    }
}

class ScriptedSocketFactory(private val socket: ScriptedJsonSocket) : JsonSocketFactory {
    val urls = mutableListOf<String>()

    override suspend fun open(url: String, timeoutMs: Long): JsonSocket {
        urls += url
        return socket
    }
}
