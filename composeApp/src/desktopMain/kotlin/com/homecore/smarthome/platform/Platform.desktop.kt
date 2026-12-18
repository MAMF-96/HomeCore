package com.homecore.smarthome.platform

import io.ktor.client.engine.HttpClientEngineFactory
import io.ktor.client.engine.cio.CIO
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

actual fun httpEngineFactory(): HttpClientEngineFactory<*> = CIO

actual fun currentTimeMillis(): Long = System.currentTimeMillis()

/** Desktop has no system speech API we can rely on; the UI falls back to the text command palette. */
class DesktopVoiceInput : VoiceInput {
    override val isSupported = false
    override val state: StateFlow<VoiceInputState> = MutableStateFlow(VoiceInputState.Idle)
    override fun start(languageTag: String) = Unit
    override fun stop() = Unit
}

class DesktopPlatformServices : PlatformServices {
    override val kind = PlatformKind.DESKTOP
    override val haptics: HapticFeedback = NoOpHaptics
    override val voiceInput: VoiceInput = DesktopVoiceInput()
    override val assistantIntents: AssistantIntentPublisher = NoOpAssistantIntents
}
