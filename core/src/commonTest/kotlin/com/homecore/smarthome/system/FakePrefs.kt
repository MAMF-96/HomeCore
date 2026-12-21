package com.homecore.smarthome.system

import com.homecore.smarthome.model.BackendType
import com.homecore.smarthome.model.HubConfig

internal class FakePrefs : com.homecore.smarthome.storage.PreferencesStorage {
    override val isDeveloperModeUnlocked = kotlinx.coroutines.flow.MutableStateFlow(false)
    override val isMockModeEnabled = kotlinx.coroutines.flow.MutableStateFlow(false)
    override val mockLatencyMs = kotlinx.coroutines.flow.MutableStateFlow(0L)
    override val simulateErrors = kotlinx.coroutines.flow.MutableStateFlow(false)
    override val languageCode = kotlinx.coroutines.flow.MutableStateFlow("en")
    override val isDarkTheme = kotlinx.coroutines.flow.MutableStateFlow(true)
    override val hubConfig = kotlinx.coroutines.flow.MutableStateFlow(HubConfig(BackendType.HOMECORE_SERVER, "192.168.1.5", 8123, apiToken = "SECRET-TOKEN"))
    override val linkedAssistants = kotlinx.coroutines.flow.MutableStateFlow(emptySet<String>())
    override val webhookUrl = kotlinx.coroutines.flow.MutableStateFlow("")
    override fun setDeveloperModeUnlocked(unlocked: Boolean) { isDeveloperModeUnlocked.value = unlocked }
    override fun setMockModeEnabled(enabled: Boolean) { isMockModeEnabled.value = enabled }
    override fun setMockLatencyMs(latencyMs: Long) { mockLatencyMs.value = latencyMs }
    override fun setSimulateErrors(enabled: Boolean) { simulateErrors.value = enabled }
    override fun setLanguageCode(code: String) { languageCode.value = code }
    override fun setDarkTheme(dark: Boolean) { isDarkTheme.value = dark }
    override fun setHubConfig(config: HubConfig) { hubConfig.value = config }
    override fun setAssistantLinked(id: String, linked: Boolean) = Unit
    override fun setWebhookUrl(url: String) { webhookUrl.value = url }
}

