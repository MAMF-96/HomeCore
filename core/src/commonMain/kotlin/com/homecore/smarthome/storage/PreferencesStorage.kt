package com.homecore.smarthome.storage

import com.homecore.smarthome.model.HubConfig
import kotlinx.coroutines.flow.StateFlow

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

/** [KeyValueStore] view over the blob part of a [PreferencesStorage]. */
fun PreferencesStorage.asKeyValueStore(): KeyValueStore = object : KeyValueStore {
    override fun read(key: String): String? = readBlob(key)
    override fun write(key: String, value: String) = writeBlob(key, value)
}
