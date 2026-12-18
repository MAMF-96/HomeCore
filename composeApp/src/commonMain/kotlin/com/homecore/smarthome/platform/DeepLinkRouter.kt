package com.homecore.smarthome.platform

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * Entry point for assistant intents arriving from the OS:
 *  - Android App Actions / shortcuts.xml deep links (homecore://...)
 *  - iOS AppIntents (SmartHomeIntents.swift) calling DeepLinkRouter.handle(...)
 *
 * Supported URIs:
 *  homecore://scene/{sceneId}
 *  homecore://device/{deviceId}/on | off
 *  homecore://command?text=turn%20on%20kitchen%20light
 */
sealed interface AssistantIntent {
    data class RunScene(val sceneId: String) : AssistantIntent
    data class SetPower(val deviceId: String, val on: Boolean) : AssistantIntent
    data class FreeText(val text: String) : AssistantIntent
}

object DeepLinkRouter {
    private val _intents = MutableSharedFlow<AssistantIntent>(
        replay = 1,
        extraBufferCapacity = 8,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val intents: SharedFlow<AssistantIntent> = _intents.asSharedFlow()

    /** Returns true if the URI was understood. Safe to call from any thread / Swift. */
    fun handle(uri: String): Boolean {
        val intent = parse(uri) ?: return false
        return _intents.tryEmit(intent)
    }

    fun runScene(sceneId: String) = _intents.tryEmit(AssistantIntent.RunScene(sceneId))
    fun setPower(deviceId: String, on: Boolean) = _intents.tryEmit(AssistantIntent.SetPower(deviceId, on))
    fun command(text: String) = _intents.tryEmit(AssistantIntent.FreeText(text))

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun consumed() = _intents.resetReplayCache()

    fun parse(uri: String): AssistantIntent? {
        if (!uri.startsWith("homecore://")) return null
        val rest = uri.removePrefix("homecore://")
        val path = rest.substringBefore('?')
        val query = rest.substringAfter('?', "")
        val parts = path.split('/').filter { it.isNotBlank() }
        return when (parts.firstOrNull()) {
            "scene" -> parts.getOrNull(1)?.let { AssistantIntent.RunScene(it) }
            "device" -> {
                val id = parts.getOrNull(1) ?: return null
                when (parts.getOrNull(2)) {
                    "on" -> AssistantIntent.SetPower(id, true)
                    "off" -> AssistantIntent.SetPower(id, false)
                    else -> null
                }
            }
            "command" -> query.split('&')
                .firstOrNull { it.startsWith("text=") }
                ?.removePrefix("text=")
                ?.let { AssistantIntent.FreeText(urlDecode(it)) }
            else -> null
        }
    }

    private fun urlDecode(s: String): String {
        val bytes = ArrayList<Byte>()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            when {
                c == '+' -> { bytes.add(' '.code.toByte()); i++ }
                c == '%' && i + 2 < s.length -> {
                    bytes.add(s.substring(i + 1, i + 3).toInt(16).toByte()); i += 3
                }
                else -> { c.toString().encodeToByteArray().forEach { bytes.add(it) }; i++ }
            }
        }
        return bytes.toByteArray().decodeToString()
    }
}
