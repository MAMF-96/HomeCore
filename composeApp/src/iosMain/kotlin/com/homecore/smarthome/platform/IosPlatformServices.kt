package com.homecore.smarthome.platform

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import platform.UIKit.UIImpactFeedbackGenerator
import platform.UIKit.UIImpactFeedbackStyle
import platform.UIKit.UINotificationFeedbackGenerator
import platform.UIKit.UINotificationFeedbackType

class IosHaptics : HapticFeedback {
    private val light = UIImpactFeedbackGenerator(UIImpactFeedbackStyle.UIImpactFeedbackStyleLight)
    private val notify = UINotificationFeedbackGenerator()
    override fun tick() { light.prepare(); light.impactOccurred() }
    override fun success() = notify.notificationOccurred(UINotificationFeedbackType.UINotificationFeedbackTypeSuccess)
    override fun error() = notify.notificationOccurred(UINotificationFeedbackType.UINotificationFeedbackTypeError)
}

/**
 * Implemented in Swift (iosApp/iosApp/SpeechRecognizerBridge.swift) with SFSpeechRecognizer +
 * AVAudioEngine. Keeping the Apple-framework code in Swift avoids fragile cinterop for Speech/AVFAudio.
 */
interface SpeechRecognizerBridge {
    fun start(languageTag: String, listener: SpeechListener)
    fun stop()
}

interface SpeechListener {
    fun onListening()
    fun onPartial(text: String)
    fun onFinal(text: String)
    fun onError(message: String)
}

/** Implemented in Swift: donates INInteractions / updates AppShortcuts for Siri. */
interface SiriShortcutDonor {
    fun donateScene(sceneId: String, title: String)
    fun donateDevice(deviceId: String, title: String)
}

class IosVoiceInput(private val bridge: SpeechRecognizerBridge?) : VoiceInput {
    override val isSupported: Boolean = bridge != null
    private val _state = MutableStateFlow<VoiceInputState>(VoiceInputState.Idle)
    override val state: StateFlow<VoiceInputState> = _state.asStateFlow()

    override fun start(languageTag: String) {
        bridge?.start(languageTag, object : SpeechListener {
            override fun onListening() { _state.value = VoiceInputState.Listening }
            override fun onPartial(text: String) { _state.value = VoiceInputState.Partial(text) }
            override fun onFinal(text: String) { _state.value = VoiceInputState.Result(text) }
            override fun onError(message: String) { _state.value = VoiceInputState.Error(message) }
        })
    }

    override fun stop() {
        bridge?.stop()
        if (_state.value is VoiceInputState.Listening || _state.value is VoiceInputState.Partial) _state.value = VoiceInputState.Idle
    }
}

class IosAssistantIntents(private val donor: SiriShortcutDonor?) : AssistantIntentPublisher {
    override fun publishScene(sceneId: String, label: String) { donor?.donateScene(sceneId, label) }
    override fun publishDevice(deviceId: String, label: String) { donor?.donateDevice(deviceId, label) }
}

class IosPlatformServices(speech: SpeechRecognizerBridge?, siri: SiriShortcutDonor?) : PlatformServices {
    override val kind = PlatformKind.IOS
    override val haptics: HapticFeedback = IosHaptics()
    override val voiceInput: VoiceInput = IosVoiceInput(speech)
    override val assistantIntents: AssistantIntentPublisher = IosAssistantIntents(siri)
}
