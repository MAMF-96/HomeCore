package com.homecore.smarthome.di

import com.homecore.smarthome.debug.DebugLogger
import com.homecore.smarthome.platform.PlatformServices
import com.homecore.smarthome.platform.httpEngineFactory
import com.homecore.smarthome.repository.DynamicSmartHomeRepository
import com.homecore.smarthome.repository.LiveSmartHomeRepository
import com.homecore.smarthome.repository.MockSmartHomeRepository
import com.homecore.smarthome.storage.PreferencesStorage
import com.homecore.smarthome.storage.SettingsPreferencesStorage
import com.homecore.smarthome.voice.AssistantIntegrations
import com.homecore.smarthome.voice.VoiceAssistantAdapter
import com.homecore.smarthome.voice.VoiceCommandHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/** Manual DI graph. One instance per process (see platform entry points). */
class AppContainer(
    val platform: PlatformServices,
    val preferences: PreferencesStorage = SettingsPreferencesStorage(),
) {
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val logger = DebugLogger()

    val httpClient = LiveSmartHomeRepository.createClient(httpEngineFactory()) { preferences.hubConfig.value }

    val mockRepository = MockSmartHomeRepository(
        scope = appScope,
        logger = logger,
        latencyMs = { preferences.mockLatencyMs.value },
        failRandomly = { preferences.simulateErrors.value },
    )
    val liveRepository = LiveSmartHomeRepository(appScope, logger, { preferences.hubConfig.value }, httpClient)

    val repository = DynamicSmartHomeRepository(
        scope = appScope,
        mock = mockRepository,
        live = liveRepository,
        useMock = preferences.isMockModeEnabled,
        logger = logger,
    )

    val voiceCommandHandler = VoiceCommandHandler()
    val voiceAssistantAdapter = VoiceAssistantAdapter()
    val assistantIntegrations = AssistantIntegrations(
        appScope, repository, preferences, voiceAssistantAdapter, logger, httpClient, platform.assistantIntents,
    )
}
