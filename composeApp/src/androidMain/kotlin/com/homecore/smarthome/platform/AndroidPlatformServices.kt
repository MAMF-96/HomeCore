package com.homecore.smarthome.platform

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import com.homecore.smarthome.R
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class AndroidHaptics(context: Context) : HapticFeedback {
    private val vibrator: Vibrator? =
        if (Build.VERSION.SDK_INT >= 31) context.getSystemService(VibratorManager::class.java)?.defaultVibrator
        else @Suppress("DEPRECATION") context.getSystemService(Vibrator::class.java)

    override fun tick() = play(VibrationEffect.EFFECT_TICK, 15)
    override fun success() = play(VibrationEffect.EFFECT_CLICK, 30)
    override fun error() = play(VibrationEffect.EFFECT_DOUBLE_CLICK, 60)

    private fun play(predefined: Int, fallbackMs: Long) {
        val v = vibrator ?: return
        if (!v.hasVibrator()) return
        runCatching {
            if (Build.VERSION.SDK_INT >= 29) v.vibrate(VibrationEffect.createPredefined(predefined))
            else v.vibrate(VibrationEffect.createOneShot(fallbackMs, VibrationEffect.DEFAULT_AMPLITUDE))
        }
    }
}

/**
 * Android SpeechRecognizer. Must be driven from the main thread; RECORD_AUDIO is requested by
 * MainActivity via [permissionRequester] the first time the mic is used.
 */
class AndroidVoiceInput(
    private val context: Context,
    private val permissionRequester: () -> Unit,
) : VoiceInput {
    override val isSupported: Boolean = SpeechRecognizer.isRecognitionAvailable(context)
    private val _state = MutableStateFlow<VoiceInputState>(VoiceInputState.Idle)
    override val state: StateFlow<VoiceInputState> = _state.asStateFlow()
    private var recognizer: SpeechRecognizer? = null

    override fun start(languageTag: String) {
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            permissionRequester(); return
        }
        stop()
        val r = SpeechRecognizer.createSpeechRecognizer(context)
        recognizer = r
        r.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) { _state.value = VoiceInputState.Listening }
            override fun onBeginningOfSpeech() = Unit
            override fun onRmsChanged(rmsdB: Float) = Unit
            override fun onBufferReceived(buffer: ByteArray?) = Unit
            override fun onEndOfSpeech() = Unit
            override fun onEvent(eventType: Int, params: Bundle?) = Unit
            override fun onError(error: Int) {
                _state.value = if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT)
                    VoiceInputState.Idle else VoiceInputState.Error("Speech error $error")
            }
            override fun onPartialResults(partialResults: Bundle?) {
                partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.let {
                    _state.value = VoiceInputState.Partial(it)
                }
            }
            override fun onResults(results: Bundle?) {
                val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                _state.value = if (text.isNullOrBlank()) VoiceInputState.Idle else VoiceInputState.Result(text)
            }
        })
        r.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, languageTag)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        })
    }

    override fun stop() {
        recognizer?.destroy()
        recognizer = null
        if (_state.value is VoiceInputState.Listening || _state.value is VoiceInputState.Partial) _state.value = VoiceInputState.Idle
    }
}

/**
 * Publishes dynamic shortcuts. Together with res/xml/shortcuts.xml these are what Google Assistant
 * App Actions use for "Hey Google, open Movie Night on HomeCore".
 */
class AndroidAssistantIntents(private val context: Context) : AssistantIntentPublisher {
    private val manager = context.getSystemService(ShortcutManager::class.java)

    override fun publishScene(sceneId: String, label: String) = push("scene_$sceneId", label, "homecore://scene/$sceneId")
    override fun publishDevice(deviceId: String, label: String) = push("device_$deviceId", label, "homecore://device/$deviceId/on")

    private fun push(id: String, label: String, uri: String) {
        val m = manager ?: return
        runCatching {
            val shortcut = ShortcutInfo.Builder(context, id)
                .setShortLabel(label.take(25))
                .setLongLabel(label)
                .setIcon(Icon.createWithResource(context, R.drawable.ic_shortcut))
                .setIntent(Intent(Intent.ACTION_VIEW, Uri.parse(uri)).setPackage(context.packageName))
                .build()
            m.pushDynamicShortcut(shortcut)
        }
    }
}

class AndroidPlatformServices(context: Context, requestMicPermission: () -> Unit) : PlatformServices {
    override val kind = PlatformKind.ANDROID
    override val haptics: HapticFeedback = AndroidHaptics(context)
    override val voiceInput: VoiceInput = AndroidVoiceInput(context, requestMicPermission)
    override val assistantIntents: AssistantIntentPublisher = AndroidAssistantIntents(context)
}
