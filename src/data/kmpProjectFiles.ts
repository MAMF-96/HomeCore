import type { KmpFileEntry } from '../types/smartHome';

export const KMP_CORE_FILES: KmpFileEntry[] = [
  {
    path: 'gradle/libs.versions.toml',
    category: 'Gradle',
    language: 'toml',
    summary: 'Version catalog for Compose Multiplatform, Kotlin, Coroutines, Serialization, Ktor, and Multiplatform Settings.',
    code: `[versions]
kotlin = "2.0.21"
agp = "8.7.2"
compose-plugin = "1.7.1"
coroutines = "1.9.0"
serialization = "1.7.3"
ktor = "3.0.1"
multiplatform-settings = "1.2.0"
kotlinx-datetime = "0.6.1"
androidx-activityCompose = "1.9.3"

[libraries]
kotlinx-coroutines-core = { module = "org.jetbrains.kotlinx:kotlinx-coroutines-core", version.ref = "coroutines" }
kotlinx-coroutines-swing = { module = "org.jetbrains.kotlinx:kotlinx-coroutines-swing", version.ref = "coroutines" }
kotlinx-serialization-json = { module = "org.jetbrains.kotlinx:kotlinx-serialization-json", version.ref = "serialization" }
kotlinx-datetime = { module = "org.jetbrains.kotlinx:kotlinx-datetime", version.ref = "kotlinx-datetime" }

ktor-client-core = { module = "io.ktor:ktor-client-core", version.ref = "ktor" }
ktor-client-websockets = { module = "io.ktor:ktor-client-websockets", version.ref = "ktor" }
ktor-client-content-negotiation = { module = "io.ktor:ktor-client-content-negotiation", version.ref = "ktor" }
ktor-serialization-json = { module = "io.ktor:ktor-serialization-kotlinx-json", version.ref = "ktor" }
ktor-client-okhttp = { module = "io.ktor:ktor-client-okhttp", version.ref = "ktor" }
ktor-client-darwin = { module = "io.ktor:ktor-client-darwin", version.ref = "ktor" }
ktor-client-cio = { module = "io.ktor:ktor-client-cio", version.ref = "ktor" }

multiplatform-settings = { module = "com.russhwolf:multiplatform-settings", version.ref = "multiplatform-settings" }
multiplatform-settings-no-arg = { module = "com.russhwolf:multiplatform-settings-no-arg", version.ref = "multiplatform-settings" }
androidx-activity-compose = { module = "androidx.activity:activity-compose", version.ref = "androidx-activityCompose" }

[plugins]
androidApplication = { id = "com.android.application", version.ref = "agp" }
composeMultiplatform = { id = "org.jetbrains.compose", version.ref = "compose-plugin" }
composeCompiler = { id = "org.jetbrains.kotlin.plugin.compose", version.ref = "kotlin" }
kotlinMultiplatform = { id = "org.jetbrains.kotlin.multiplatform", version.ref = "kotlin" }
kotlinSerialization = { id = "org.jetbrains.kotlin.plugin.serialization", version.ref = "kotlin" }`,
  },
  {
    path: 'composeApp/build.gradle.kts',
    category: 'Gradle',
    language: 'gradle',
    summary: 'KMP build script targeting Android, iOS (arm64/simulator), and Desktop JVM (Windows/macOS/Linux).',
    code: `import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.androidApplication)
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.composeCompiler)
    alias(libs.plugins.kotlinSerialization)
}

kotlin {
    androidTarget {
        compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
    }

    listOf(iosX64(), iosArm64(), iosSimulatorArm64()).forEach { iosTarget ->
        iosTarget.binaries.framework {
            baseName = "ComposeApp"
            isStatic = true
        }
    }

    jvm("desktop")

    sourceSets {
        commonMain.dependencies {
            implementation(compose.runtime)
            implementation(compose.foundation)
            implementation(compose.material3)
            implementation(compose.materialIconsExtended)
            implementation(compose.ui)
            implementation(compose.components.resources)

            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.serialization.json)
            implementation(libs.kotlinx.datetime)
            implementation(libs.ktor.client.core)
            implementation(libs.ktor.client.websockets)
            implementation(libs.ktor.client.content.negotiation)
            implementation(libs.ktor.serialization.json)
            implementation(libs.multiplatform.settings)
            implementation(libs.multiplatform.settings.no.arg)
        }

        androidMain.dependencies {
            implementation(libs.androidx.activity.compose)
            implementation(libs.ktor.client.okhttp)
        }

        iosMain.dependencies {
            implementation(libs.ktor.client.darwin)
        }

        val desktopMain by getting {
            dependencies {
                implementation(compose.desktop.currentOs)
                implementation(libs.kotlinx.coroutines.swing)
                implementation(libs.ktor.client.cio)
            }
        }
    }
}

android {
    namespace = "com.homecore.smarthome"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.homecore.smarthome"
        minSdk = 26
        targetSdk = 35
        versionCode = 42
        versionName = "1.4.2"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

compose.desktop {
    application {
        mainClass = "com.homecore.smarthome.MainKt"
        nativeDistributions {
            targetFormats(TargetFormat.Dmg, TargetFormat.Msi, TargetFormat.Deb)
            packageName = "HomeCore"
            packageVersion = "1.4.2"
        }
    }
}`,
  },
  {
    path: 'composeApp/src/androidMain/res/xml/shortcuts.xml',
    category: 'Android',
    language: 'xml',
    summary: 'Google Assistant App Actions shortcuts definition for launching scenes and toggling devices.',
    code: `<?xml version="1.0" encoding="utf-8"?>
<shortcuts xmlns:android="http://schemas.android.com/apk/res/android">
    <capability android:name="actions.intent.OPEN_APP_FEATURE">
        <intent
            android:action="android.intent.action.VIEW"
            android:targetPackage="com.homecore.smarthome"
            android:targetClass="com.homecore.smarthome.MainActivity">
            <parameter
                android:name="feature"
                android:key="feature" />
        </intent>
    </capability>

    <capability android:name="custom.actions.intent.TOGGLE_SMART_DEVICE">
        <intent
            android:action="com.homecore.action.VOICE_COMMAND"
            android:targetPackage="com.homecore.smarthome"
            android:targetClass="com.homecore.smarthome.MainActivity">
            <parameter android:name="deviceName" android:key="device_name" />
            <parameter android:name="action" android:key="device_action" />
        </intent>
    </capability>

    <shortcut
        android:shortcutId="scene_movie_night"
        android:enabled="true"
        android:shortcutShortLabel="@string/scene_movie_night">
        <capability-binding android:key="actions.intent.OPEN_APP_FEATURE">
            <parameter-binding
                android:key="feature"
                android:value="movie_night" />
        </capability-binding>
    </shortcut>

    <shortcut
        android:shortcutId="scene_away_mode"
        android:enabled="true"
        android:shortcutShortLabel="@string/scene_away_mode">
        <capability-binding android:key="actions.intent.OPEN_APP_FEATURE">
            <parameter-binding
                android:key="feature"
                android:value="away_mode" />
        </capability-binding>
    </shortcut>
</shortcuts>`,
  },
  {
    path: 'iosApp/iosApp/SmartHomeIntents.swift',
    category: 'iOS',
    language: 'swift',
    summary: 'Apple Siri & AppIntents bridge invoking shared Kotlin VoiceCommandHandler from Shortcuts.',
    code: `import AppIntents
import ComposeApp

struct ToggleSmartDeviceIntent: AppIntent {
    static var title: LocalizedStringResource = "Control Smart Home Device"
    static var description = IntentDescription("Toggle a light, switch, or AC via HomeCore.")

    @Parameter(title: "Device Name")
    var deviceName: String

    @Parameter(title: "Turn On")
    var turnOn: Bool

    static var parameterSummary: some ParameterSummary {
        Summary("Turn \\(\\.$deviceName) \\(\\.$turnOn)")
    }

    func perform() async throws -> some IntentResult & ProvidesDialog {
        let action = turnOn ? "turn on" : "turn off"
        let phrase = "\\(action) \\(deviceName)"
        let bridge = AssistantBridgeHolder.shared
        let summary = try await bridge.executeVoicePhrase(phrase: phrase)
        return .result(dialog: IntentDialog("\\(summary)"))
    }
}

struct ActivateSceneIntent: AppIntent {
    static var title: LocalizedStringResource = "Activate HomeCore Scene"

    @Parameter(title: "Scene")
    var sceneName: String

    func perform() async throws -> some IntentResult & ProvidesDialog {
        let bridge = AssistantBridgeHolder.shared
        let result = try await bridge.activateScene(name: sceneName)
        return .result(dialog: IntentDialog("Activated \\(sceneName): \\(result)"))
    }
}

struct HomeCoreShortcuts: AppShortcutsProvider {
    static var appShortcuts: [AppShortcut] {
        AppShortcut(
            intent: ActivateSceneIntent(),
            phrases: [
                "Activate \\(\\.$sceneName) in \\(.applicationName)",
                "Run \\(\\.$sceneName) scene on \\(.applicationName)"
            ],
            shortTitle: "Run Scene",
            systemImageName: "house.fill"
        )
        AppShortcut(
            intent: ToggleSmartDeviceIntent(),
            phrases: [
                "Switch \\(\\.$deviceName) in \\(.applicationName)"
            ],
            shortTitle: "Toggle Device",
            systemImageName: "lightbulb.fill"
        )
    }
}`,
  },
  {
    path: 'composeApp/src/commonMain/kotlin/com/homecore/smarthome/model/SmartHomeModels.kt',
    category: 'Common',
    language: 'kotlin',
    summary: 'Serializable data models for devices, rooms, scenes, automation rules, and debug logs.',
    code: `package com.homecore.smarthome.model

import kotlinx.serialization.Serializable

@Serializable
enum class RoomId(val labelEn: String, val labelAr: String) {
    ALL("All Rooms", "كل الغرف"),
    LIVING_ROOM("Living Room", "الصالة"),
    BEDROOM("Bedroom", "غرفة النوم"),
    KITCHEN("Kitchen", "المطبخ")
}

@Serializable
enum class DeviceType { SWITCH, LIGHT, AC, SENSOR }

@Serializable
enum class AcMode { COOL, HEAT, FAN, AUTO }

@Serializable
enum class RepositorySource { MOCK, LIVE }

@Serializable
data class SmartDevice(
    val id: String,
    val name: String,
    val nameAr: String,
    val room: RoomId,
    val type: DeviceType,
    val isOnline: Boolean = true,
    val isOn: Boolean = false,
    val protocol: String = "MQTT",
    val ipAddress: String = "192.168.1.40",
    // Switch / Plug
    val powerWatts: Double? = null,
    val dailyKwh: Double? = null,
    // Smart Light
    val brightness: Int? = null,
    val colorTempKelvin: Int? = null,
    val rgbHex: String? = null,
    // Air Conditioner
    val targetTempC: Int? = null,
    val ambientTempC: Double? = null,
    val acMode: AcMode? = null,
    // Environmental Sensor
    val temperatureC: Double? = null,
    val humidityPercent: Int? = null,
    val batteryPercent: Int? = null
)

@Serializable
data class DeviceCommand(
    val deviceId: String,
    val isOn: Boolean? = null,
    val brightness: Int? = null,
    val colorTempKelvin: Int? = null,
    val targetTempC: Int? = null,
    val acMode: AcMode? = null
)

@Serializable
data class SmartScene(
    val id: String,
    val name: String,
    val nameAr: String,
    val description: String,
    val commands: List<DeviceCommand>
)

@Serializable
data class AutomationRule(
    val id: String,
    val name: String,
    val conditionText: String,
    val actionText: String,
    val enabled: Boolean = true
)

@Serializable
data class HubConfig(
    val brokerHost: String = "192.168.1.10",
    val mqttPort: Int = 1883,
    val httpPort: Int = 8080,
    val topicPrefix: String = "homecore/v1",
    val useTls: Boolean = false
)

@Serializable
data class DebugLogEntry(
    val id: String,
    val timestamp: String,
    val source: RepositorySource,
    val channel: String,
    val summary: String,
    val payloadJson: String? = null,
    val isError: Boolean = false,
    val latencyMs: Long? = null
)`,
  },
  {
    path: 'composeApp/src/commonMain/kotlin/com/homecore/smarthome/storage/PreferencesStorage.kt',
    category: 'Common',
    language: 'kotlin',
    summary: 'Multiplatform Settings wrapper persisting Developer Mode, Mock Mode, latency, and locale.',
    code: `package com.homecore.smarthome.storage

import com.homecore.smarthome.model.HubConfig
import com.russhwolf.settings.Settings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

class PreferencesStorage(private val settings: Settings = Settings()) {
    private val json = Json { ignoreUnknownKeys = true }

    private val _isDeveloperModeUnlocked = MutableStateFlow(
        settings.getBoolean(KEY_DEV_MODE, false)
    )
    val isDeveloperModeUnlocked: StateFlow<Boolean> = _isDeveloperModeUnlocked.asStateFlow()

    private val _isMockModeEnabled = MutableStateFlow(
        settings.getBoolean(KEY_MOCK_MODE, true)
    )
    val isMockModeEnabled: StateFlow<Boolean> = _isMockModeEnabled.asStateFlow()

    private val _mockLatencyMs = MutableStateFlow(
        settings.getLong(KEY_MOCK_LATENCY, 280L)
    )
    val mockLatencyMs: StateFlow<Long> = _mockLatencyMs.asStateFlow()

    private val _simulateErrors = MutableStateFlow(
        settings.getBoolean(KEY_SIM_ERRORS, false)
    )
    val simulateErrors: StateFlow<Boolean> = _simulateErrors.asStateFlow()

    private val _languageCode = MutableStateFlow(
        settings.getString(KEY_LANG, "en")
    )
    val languageCode: StateFlow<String> = _languageCode.asStateFlow()

    fun setDeveloperModeUnlocked(unlocked: Boolean) {
        settings.putBoolean(KEY_DEV_MODE, unlocked)
        _isDeveloperModeUnlocked.value = unlocked
    }

    fun setMockModeEnabled(enabled: Boolean) {
        settings.putBoolean(KEY_MOCK_MODE, enabled)
        _isMockModeEnabled.value = enabled
    }

    fun setMockLatencyMs(latencyMs: Long) {
        settings.putLong(KEY_MOCK_LATENCY, latencyMs.coerceIn(0L, 2000L))
        _mockLatencyMs.value = latencyMs.coerceIn(0L, 2000L)
    }

    fun setSimulateErrors(enabled: Boolean) {
        settings.putBoolean(KEY_SIM_ERRORS, enabled)
        _simulateErrors.value = enabled
    }

    fun setLanguageCode(code: String) {
        settings.putString(KEY_LANG, code)
        _languageCode.value = code
    }

    fun saveHubConfig(config: HubConfig) {
        settings.putString(KEY_HUB_CONFIG, json.encodeToString(config))
    }

    fun loadHubConfig(): HubConfig {
        val raw = settings.getStringOrNull(KEY_HUB_CONFIG) ?: return HubConfig()
        return runCatching { json.decodeFromString<HubConfig>(raw) }.getOrDefault(HubConfig())
    }

    companion object {
        private const val KEY_DEV_MODE = "dev_mode_unlocked"
        private const val KEY_MOCK_MODE = "mock_mode_enabled"
        private const val KEY_MOCK_LATENCY = "mock_latency_ms"
        private const val KEY_SIM_ERRORS = "simulate_errors"
        private const val KEY_LANG = "language_code"
        private const val KEY_HUB_CONFIG = "hub_config_json"
    }
}`,
  },
  {
    path: 'composeApp/src/commonMain/kotlin/com/homecore/smarthome/platform/PlatformContracts.kt',
    category: 'Common',
    language: 'kotlin',
    summary: 'Clean expect declarations for Haptic Feedback, Speech-to-Text, and Assistant Intents.',
    code: `package com.homecore.smarthome.platform

import kotlinx.coroutines.flow.Flow

interface HapticFeedbackController {
    fun impactLight()
    fun impactSuccess()
    fun impactError()
}

interface VoiceInputController {
    val isSupported: Boolean
    val recognizedText: Flow<String>
    fun startListening(languageTag: String = "en-US")
    fun stopListening()
}

expect fun createHapticFeedback(): HapticFeedbackController
expect fun createVoiceInputController(): VoiceInputController
expect fun isDesktopPlatform(): Boolean`,
  },
  {
    path: 'composeApp/src/androidMain/kotlin/com/homecore/smarthome/platform/PlatformActuals.android.kt',
    category: 'Android',
    language: 'kotlin',
    summary: 'Android actual implementations using VibrationEffect and SpeechRecognizer.',
    code: `package com.homecore.smarthome.platform

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow

lateinit var appContext: Context

actual fun createHapticFeedback(): HapticFeedbackController = object : HapticFeedbackController {
    private val vibrator = appContext.getSystemService(Vibrator::class.java)

    override fun impactLight() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            vibrator?.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK))
        }
    }

    override fun impactSuccess() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            vibrator?.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK))
        }
    }

    override fun impactError() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            vibrator?.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_DOUBLE_CLICK))
        }
    }
}

actual fun createVoiceInputController(): VoiceInputController = object : VoiceInputController {
    private val results = MutableSharedFlow<String>(extraBufferCapacity = 4)
    override val isSupported: Boolean = SpeechRecognizer.isRecognitionAvailable(appContext)
    override val recognizedText: Flow<String> = results
    private var recognizer: SpeechRecognizer? = null

    override fun startListening(languageTag: String) {
        if (!isSupported) return
        recognizer = SpeechRecognizer.createSpeechRecognizer(appContext).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onResults(bundle: Bundle?) {
                    val text = bundle?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                    if (!text.isNullOrBlank()) results.tryEmit(text)
                }
                override fun onReadyForSpeech(params: Bundle?) = Unit
                override fun onBeginningOfSpeech() = Unit
                override fun onRmsChanged(rmsdB: Float) = Unit
                override fun onBufferReceived(buffer: ByteArray?) = Unit
                override fun onEndOfSpeech() = Unit
                override fun onError(error: Int) = Unit
                override fun onPartialResults(partialResults: Bundle?) = Unit
                override fun onEvent(eventType: Int, params: Bundle?) = Unit
            })
            startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, languageTag)
            })
        }
    }

    override fun stopListening() {
        recognizer?.stopListening()
        recognizer?.destroy()
        recognizer = null
    }
}

actual fun isDesktopPlatform(): Boolean = false`,
  },
  {
    path: 'composeApp/src/iosMain/kotlin/com/homecore/smarthome/platform/PlatformActuals.ios.kt',
    category: 'iOS',
    language: 'kotlin',
    summary: 'iOS actual implementations using UIImpactFeedbackGenerator and SFSpeechRecognizer.',
    code: `package com.homecore.smarthome.platform

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import platform.Foundation.NSLocale
import platform.Speech.SFSpeechRecognizer
import platform.UIKit.UIImpactFeedbackGenerator
import platform.UIKit.UIImpactFeedbackStyle
import platform.UIKit.UINotificationFeedbackGenerator
import platform.UIKit.UINotificationFeedbackType

actual fun createHapticFeedback(): HapticFeedbackController = object : HapticFeedbackController {
    private val light = UIImpactFeedbackGenerator(UIImpactFeedbackStyle.UIImpactFeedbackStyleLight)
    private val notifier = UINotificationFeedbackGenerator()

    override fun impactLight() = light.impactOccurred()
    override fun impactSuccess() = notifier.notificationOccurred(UINotificationFeedbackType.UINotificationFeedbackTypeSuccess)
    override fun impactError() = notifier.notificationOccurred(UINotificationFeedbackType.UINotificationFeedbackTypeError)
}

actual fun createVoiceInputController(): VoiceInputController = object : VoiceInputController {
    private val results = MutableSharedFlow<String>(extraBufferCapacity = 4)
    private val recognizer = SFSpeechRecognizer(NSLocale("en-US"))
    override val isSupported: Boolean = recognizer?.isAvailable() == true
    override val recognizedText: Flow<String> = results

    override fun startListening(languageTag: String) {
        // AVAudioEngine + SFSpeechAudioBufferRecognitionRequest bridge
        // Forward final transcript to results.tryEmit(transcript)
    }

    override fun stopListening() = Unit
}

actual fun isDesktopPlatform(): Boolean = false`,
  },
  {
    path: 'composeApp/src/desktopMain/kotlin/com/homecore/smarthome/platform/PlatformActuals.jvm.kt',
    category: 'Desktop',
    language: 'kotlin',
    summary: 'Desktop JVM actuals with no-op haptics and command palette fallback for voice input.',
    code: `package com.homecore.smarthome.platform

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

actual fun createHapticFeedback(): HapticFeedbackController = object : HapticFeedbackController {
    override fun impactLight() = Unit
    override fun impactSuccess() = Unit
    override fun impactError() = Unit
}

actual fun createVoiceInputController(): VoiceInputController = object : VoiceInputController {
    override val isSupported: Boolean = false // Desktop opens text command palette fallback
    override val recognizedText: Flow<String> = emptyFlow()
    override fun startListening(languageTag: String) = Unit
    override fun stopListening() = Unit
}

actual fun isDesktopPlatform(): Boolean = true`,
  },
];
