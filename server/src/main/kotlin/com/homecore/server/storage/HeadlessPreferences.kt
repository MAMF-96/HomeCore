package com.homecore.server.storage

import com.homecore.smarthome.model.HubConfig
import com.homecore.smarthome.storage.KeyValueStore
import com.homecore.smarthome.storage.PreferencesStorage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * [PreferencesStorage] for the headless server: UI preferences are in-memory defaults (there is no UI), the blob
 * part (the Local Hub state, entity registries) is persisted through [store].
 */
class HeadlessPreferences(private val store: KeyValueStore) : PreferencesStorage {
    private val developerMode = MutableStateFlow(false)
    private val mockMode = MutableStateFlow(false)
    private val mockLatency = MutableStateFlow(0L)
    private val simulate = MutableStateFlow(false)
    private val language = MutableStateFlow("en")
    private val darkTheme = MutableStateFlow(false)
    private val hub = MutableStateFlow(HubConfig())
    private val assistants = MutableStateFlow<Set<String>>(emptySet())
    private val webhook = MutableStateFlow("")

    override val isDeveloperModeUnlocked: StateFlow<Boolean> = developerMode.asStateFlow()
    override val isMockModeEnabled: StateFlow<Boolean> = mockMode.asStateFlow()
    override val mockLatencyMs: StateFlow<Long> = mockLatency.asStateFlow()
    override val simulateErrors: StateFlow<Boolean> = simulate.asStateFlow()
    override val languageCode: StateFlow<String> = language.asStateFlow()
    override val isDarkTheme: StateFlow<Boolean> = darkTheme.asStateFlow()
    override val hubConfig: StateFlow<HubConfig> = hub.asStateFlow()
    override val linkedAssistants: StateFlow<Set<String>> = assistants.asStateFlow()
    override val webhookUrl: StateFlow<String> = webhook.asStateFlow()

    override fun setDeveloperModeUnlocked(unlocked: Boolean) { developerMode.value = unlocked }
    override fun setMockModeEnabled(enabled: Boolean) { mockMode.value = enabled }
    override fun setMockLatencyMs(latencyMs: Long) { mockLatency.value = latencyMs }
    override fun setSimulateErrors(enabled: Boolean) { simulate.value = enabled }
    override fun setLanguageCode(code: String) { language.value = code }
    override fun setDarkTheme(dark: Boolean) { darkTheme.value = dark }
    override fun setHubConfig(config: HubConfig) { hub.value = config }
    override fun setAssistantLinked(id: String, linked: Boolean) {
        assistants.value = if (linked) assistants.value + id else assistants.value - id
    }
    override fun setWebhookUrl(url: String) { webhook.value = url }

    override fun readBlob(key: String): String? = store.read(key)
    override fun writeBlob(key: String, value: String) = store.write(key, value)
}
