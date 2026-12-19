package com.homecore.smarthome.platform

import io.ktor.client.engine.HttpClientEngineFactory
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

/**
 * Publishes app shortcuts to the OS assistant (Android dynamic shortcuts for App Actions,
 * iOS Siri donations through the Swift AppIntents layer, Desktop no-op).
 */
interface AssistantIntentPublisher {
    fun publishScene(sceneId: String, label: String)
    fun publishDevice(deviceId: String, label: String)
}

interface PlatformServices {
    val kind: PlatformKind
    val haptics: HapticFeedback
    val voiceInput: VoiceInput
    val assistantIntents: AssistantIntentPublisher
}

expect fun httpEngineFactory(): HttpClientEngineFactory<*>

expect fun currentTimeMillis(): Long

object NoOpHaptics : HapticFeedback {
    override fun tick() = Unit
    override fun success() = Unit
    override fun error() = Unit
}

object NoOpAssistantIntents : AssistantIntentPublisher {
    override fun publishScene(sceneId: String, label: String) = Unit
    override fun publishDevice(deviceId: String, label: String) = Unit
}

/** This device's private IPv4 address on the LAN (used to pick the subnet to scan), or null if unknown. */
expect fun localIpv4(): String?

/** [n] cryptographically secure random bytes (nonces, cnonces) from the platform CSPRNG. */
expect fun secureRandomBytes(n: Int): ByteArray
