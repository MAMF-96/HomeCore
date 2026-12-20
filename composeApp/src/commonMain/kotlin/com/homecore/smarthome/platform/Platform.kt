package com.homecore.smarthome.platform

import kotlinx.coroutines.flow.StateFlow

enum class PlatformKind { ANDROID, IOS, DESKTOP, WEB }

/** Haptics: Android Vibrator, iOS UIImpactFeedbackGenerator, Desktop no-op. */
interface HapticFeedback {
    fun tick()
    fun success()
    fun error()
}

sealed interface VoiceInputState {
    data object Idle : VoiceInputState
    data object Listening : VoiceInputState
    data class Partial(val text: String) : VoiceInputState
    data class Result(val text: String) : VoiceInputState
    data class Error(val message: String) : VoiceInputState
}

/**
 * Speech-to-text. Android SpeechRecognizer, iOS SFSpeechRecognizer (via Swift bridge),
 * Desktop reports [isSupported] = false and the UI falls back to the text command palette.
 */
interface VoiceInput {
    val isSupported: Boolean
    val state: StateFlow<VoiceInputState>
    fun start(languageTag: String)
    fun stop()
}

interface PlatformServices {
    val kind: PlatformKind
    val haptics: HapticFeedback
    val voiceInput: VoiceInput
    val assistantIntents: AssistantIntentPublisher
    /** Finds HomeCore servers on the LAN (`_homecore._tcp`); platforms without mDNS support return none. */
    val serverDiscovery: ServerDiscovery get() = NoServerDiscovery
}

/** A HomeCore server seen on the LAN. */
data class DiscoveredServer(val name: String, val host: String, val port: Int, val version: String?)

fun interface ServerDiscovery {
    /** Browses for [timeoutMs] and returns what answered (empty when unsupported or nothing found). */
    suspend fun discover(timeoutMs: Long): List<DiscoveredServer>
}

object NoServerDiscovery : ServerDiscovery {
    override suspend fun discover(timeoutMs: Long): List<DiscoveredServer> = emptyList()
}

object NoOpHaptics : HapticFeedback {
    override fun tick() = Unit
    override fun success() = Unit
    override fun error() = Unit
}

