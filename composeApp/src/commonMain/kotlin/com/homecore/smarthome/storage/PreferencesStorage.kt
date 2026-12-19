package com.homecore.smarthome.storage

import com.homecore.smarthome.model.HubConfig
import com.russhwolf.settings.Settings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json

/**
 * Reactive key/value persistence on top of multiplatform-settings
 * (SharedPreferences on Android, NSUserDefaults on iOS, java.util.prefs on Desktop).
 */
interface PreferencesStorage {
    val isDeveloperModeUnlocked: StateFlow<Boolean>
    val isMockModeEnabled: StateFlow<Boolean>
    val mockLatencyMs: StateFlow<Long>
    val simulateErrors: StateFlow<Boolean>
    val languageCode: StateFlow<String>
    val isDarkTheme: StateFlow<Boolean>
    val hubConfig: StateFlow<HubConfig>
    val linkedAssistants: StateFlow<Set<String>>
    val webhookUrl: StateFlow<String>

    fun setDeveloperModeUnlocked(unlocked: Boolean)
    fun setMockModeEnabled(enabled: Boolean)
    fun setMockLatencyMs(latencyMs: Long)
    fun setSimulateErrors(enabled: Boolean)
    fun setLanguageCode(code: String)
    fun setDarkTheme(dark: Boolean)
    fun setHubConfig(config: HubConfig)
    fun setAssistantLinked(id: String, linked: Boolean)
    fun setWebhookUrl(url: String)

    /** Raw string storage for larger JSON documents (e.g. the Local Hub's state). */
    fun readBlob(key: String): String? = null
    fun writeBlob(key: String, value: String) {}
}

class SettingsPreferencesStorage(
    private val settings: Settings = Settings(),
) : PreferencesStorage {
    private val json = Json { ignoreUnknownKeys = true }

    private val devMode = MutableStateFlow(settings.getBoolean(KEY_DEV_MODE, false))
    // Off unless the user turns it on (Developer Mode → Mock Mode, or "Try the demo" on the welcome card).
    private val mockMode = MutableStateFlow(settings.getBoolean(KEY_MOCK_MODE, false))
    private val latency = MutableStateFlow(settings.getLong(KEY_LATENCY, 250L))
    private val simErrors = MutableStateFlow(settings.getBoolean(KEY_SIM_ERRORS, false))
    private val lang = MutableStateFlow(settings.getString(KEY_LANG, "en"))
    private val dark = MutableStateFlow(settings.getBoolean(KEY_DARK, true))
    private val hub = MutableStateFlow(
        settings.getStringOrNull(KEY_HUB)
            ?.let { runCatching { json.decodeFromString<HubConfig>(it) }.getOrNull() }
            ?: HubConfig( // first run: standalone hub where the platform can open LAN sockets, else Home Assistant
            backend = if (com.homecore.smarthome.integration.net.platformSupportsLocalHub) com.homecore.smarthome.model.BackendType.LOCAL_HUB
            else com.homecore.smarthome.model.BackendType.HOME_ASSISTANT,
        )
    )
    private val assistants = MutableStateFlow(
        settings.getString(KEY_ASSISTANTS, "").split(',').filter { it.isNotBlank() }.toSet()
    )
    private val webhook = MutableStateFlow(settings.getString(KEY_WEBHOOK, ""))

    override val isDeveloperModeUnlocked = devMode.asStateFlow()
    override val isMockModeEnabled = mockMode.asStateFlow()
    override val mockLatencyMs = latency.asStateFlow()
    override val simulateErrors = simErrors.asStateFlow()
    override val languageCode = lang.asStateFlow()
    override val isDarkTheme = dark.asStateFlow()
    override val hubConfig = hub.asStateFlow()
    override val linkedAssistants = assistants.asStateFlow()
    override val webhookUrl = webhook.asStateFlow()

    override fun setDeveloperModeUnlocked(unlocked: Boolean) {
        settings.putBoolean(KEY_DEV_MODE, unlocked); devMode.value = unlocked
    }

    override fun setMockModeEnabled(enabled: Boolean) {
        settings.putBoolean(KEY_MOCK_MODE, enabled); mockMode.value = enabled
    }

    override fun setMockLatencyMs(latencyMs: Long) {
        val v = latencyMs.coerceIn(0L, 2000L)
        settings.putLong(KEY_LATENCY, v); latency.value = v
    }

    override fun setSimulateErrors(enabled: Boolean) {
        settings.putBoolean(KEY_SIM_ERRORS, enabled); simErrors.value = enabled
    }

    override fun setLanguageCode(code: String) {
        settings.putString(KEY_LANG, code); lang.value = code
    }

    override fun setDarkTheme(dark: Boolean) {
        settings.putBoolean(KEY_DARK, dark); this.dark.value = dark
    }

    override fun setHubConfig(config: HubConfig) {
        settings.putString(KEY_HUB, json.encodeToString(HubConfig.serializer(), config)); hub.value = config
    }

    override fun setAssistantLinked(id: String, linked: Boolean) {
        val next = if (linked) assistants.value + id else assistants.value - id
        settings.putString(KEY_ASSISTANTS, next.joinToString(",")); assistants.value = next
    }

    override fun setWebhookUrl(url: String) {
        settings.putString(KEY_WEBHOOK, url); webhook.value = url
    }

    override fun readBlob(key: String): String? = settings.getStringOrNull(key)
    override fun writeBlob(key: String, value: String) = settings.putString(key, value)

    private companion object {
        const val KEY_DEV_MODE = "dev_mode_unlocked"
        const val KEY_MOCK_MODE = "mock_mode_enabled"
        const val KEY_LATENCY = "mock_latency_ms"
        const val KEY_SIM_ERRORS = "simulate_errors"
        const val KEY_LANG = "language_code"
        const val KEY_DARK = "dark_theme"
        const val KEY_HUB = "hub_config_json"
        const val KEY_ASSISTANTS = "linked_assistants"
        const val KEY_WEBHOOK = "webhook_url"
    }
}
