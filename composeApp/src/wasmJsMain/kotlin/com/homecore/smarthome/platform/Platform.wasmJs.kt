package com.homecore.smarthome.platform

import io.ktor.client.engine.HttpClientEngineFactory
import io.ktor.client.engine.js.Js
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

actual fun httpEngineFactory(): HttpClientEngineFactory<*> = Js

private fun jsDateNow(): Double = js("Date.now()")

actual fun currentTimeMillis(): Long = jsDateNow().toLong()

/** Browsers do not expose the LAN address; LAN scanning needs the desktop/mobile app anyway. */
actual fun localIpv4(): String? = null

/** The UI falls back to the text command palette. */
class WebVoiceInput : VoiceInput {
    override val isSupported = false
    override val state: StateFlow<VoiceInputState> = MutableStateFlow(VoiceInputState.Idle)
    override fun start(languageTag: String) = Unit
    override fun stop() = Unit
}

class WebPlatformServices : PlatformServices {
    override val kind = PlatformKind.WEB
    override val haptics: HapticFeedback = NoOpHaptics
    override val voiceInput: VoiceInput = WebVoiceInput()
    override val assistantIntents: AssistantIntentPublisher = NoOpAssistantIntents
}
