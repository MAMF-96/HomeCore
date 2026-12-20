package com.homecore.smarthome.platform

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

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

actual fun createSystemNotifier(): SystemNotifier = NoOpSystemNotifier
