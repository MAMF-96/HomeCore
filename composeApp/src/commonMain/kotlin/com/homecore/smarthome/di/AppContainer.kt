package com.homecore.smarthome.di

import com.homecore.smarthome.debug.DebugLogger
import com.homecore.smarthome.platform.PlatformServices
import com.homecore.smarthome.platform.httpEngineFactory
import com.homecore.smarthome.history.HistoryRecorder
import com.homecore.smarthome.model.BackendType
import com.homecore.smarthome.repository.DynamicSmartHomeRepository
import com.homecore.smarthome.repository.HomeAssistantRepository
import com.homecore.smarthome.repository.LiveSmartHomeRepository
import com.homecore.smarthome.repository.MockSmartHomeRepository
import com.homecore.smarthome.storage.PreferencesStorage
import com.homecore.smarthome.storage.SettingsPreferencesStorage
import com.homecore.smarthome.storage.asKeyValueStore
import com.homecore.smarthome.voice.AssistantIntegrations
import com.homecore.smarthome.voice.VoiceAssistantAdapter
import com.homecore.smarthome.voice.VoiceCommandHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

/** Manual DI graph. One instance per process (see platform entry points). */
class AppContainer(
    val platform: PlatformServices,
    val preferences: PreferencesStorage = SettingsPreferencesStorage(),
) {
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val logger = DebugLogger()

    val httpClient = LiveSmartHomeRepository.createClient(httpEngineFactory()) { preferences.hubConfig.value }

    /** Automation `notify` actions + other user-facing alerts (shown as snackbars). */
    val notifications = MutableSharedFlow<String>(extraBufferCapacity = 16)

    val mockRepository = MockSmartHomeRepository(
        scope = appScope,
        logger = logger,
        latencyMs = { preferences.mockLatencyMs.value },
        failRandomly = { preferences.simulateErrors.value },
        notify = { notifications.tryEmit(it) },
    )
    val hubRepository = LiveSmartHomeRepository(appScope, logger, { preferences.hubConfig.value }, httpClient)
    val homeAssistantRepository = HomeAssistantRepository(appScope, logger, { preferences.hubConfig.value }, httpClient)
    /** Client mode: a HomeCore server (`:server`) over its HA-compatible WebSocket API. */
    val serverRepository = com.homecore.smarthome.repository.ServerSmartHomeRepository(appScope, logger, { preferences.hubConfig.value }, httpClient)

    /** Plain client for LAN devices: never carries the hub/HA bearer token to third-party devices. */
    val lanHttpClient = io.ktor.client.HttpClient(httpEngineFactory()) {
        expectSuccess = false
        install(io.ktor.client.plugins.HttpTimeout) { requestTimeoutMillis = 6_000; connectTimeoutMillis = 3_000 }
    }
    val localHubRepository = com.homecore.smarthome.repository.LocalHubRepository(
        appScope, logger, preferences, lanHttpClient, notify = { notifications.tryEmit(it) },
    )

    /** Finds cameras on the current Wi-Fi (Local Hub only; never runs in the browser) and offers them on Home. */
    val cameraDiscoveryStore = com.homecore.smarthome.discovery.CameraDiscoveryStore(preferences)
    val systemNotifier = com.homecore.smarthome.platform.createSystemNotifier()
    private val integrationConfigs = localHubRepository.integrations
        .map { list -> list.map { it.config } }
        .stateIn(appScope, SharingStarted.Eagerly, emptyList())
    private val localHubActive = combine(preferences.hubConfig, preferences.isMockModeEnabled) { hub, mock ->
        com.homecore.smarthome.integration.net.platformSupportsLocalHub && hub.backend == BackendType.LOCAL_HUB && !mock
    }

    /** Finds Hue bridges, Cast devices and Sonos speakers (mDNS / SSDP) and offers them next to the integrations. */
    val networkDeviceScanner = com.homecore.smarthome.discovery.NetworkDeviceScanner(
        scope = appScope,
        store = cameraDiscoveryStore,
        integrations = integrationConfigs,
        detector = com.homecore.smarthome.discovery.LanNetworkDeviceDetector(
            com.homecore.smarthome.integration.net.KtorNetHttp(lanHttpClient),
        ),
        notifier = systemNotifier,
        active = localHubActive,
        arabic = { preferences.languageCode.value == "ar" },
    )
    val cameraScanner = com.homecore.smarthome.discovery.CameraAutoScanner(
        scope = appScope,
        store = cameraDiscoveryStore,
        integrations = localHubRepository.integrations
            .map { list -> list.map { it.config } }
            .stateIn(appScope, SharingStarted.Eagerly, emptyList()),
        detector = com.homecore.smarthome.discovery.LanCameraDetector(
            http = lanHttpClient,
            configuredHosts = { localHubRepository.integrations.value.map { it.config.host } },
        ),
        notifier = systemNotifier,
        active = combine(preferences.hubConfig, preferences.isMockModeEnabled) { hub, mock ->
            com.homecore.smarthome.integration.net.platformSupportsLocalHub && hub.backend == BackendType.LOCAL_HUB && !mock
        },
        arabic = { preferences.languageCode.value == "ar" },
    )

    val repository = DynamicSmartHomeRepository(
        scope = appScope,
        mock = mockRepository,
        liveBackends = mapOf(
            BackendType.HOMECORE_HUB to hubRepository,
            BackendType.HOME_ASSISTANT to homeAssistantRepository,
            BackendType.LOCAL_HUB to localHubRepository,
            BackendType.HOMECORE_SERVER to serverRepository,
        ),
        useMock = preferences.isMockModeEnabled,
        hubConfig = preferences.hubConfig,
        logger = logger,
    )

    /** Local recorder for Logbook, History graphs and the Energy dashboard (works for every backend). */
    val history = HistoryRecorder(appScope, repository.devices)

    val voiceCommandHandler = VoiceCommandHandler()
    val voiceAssistantAdapter = VoiceAssistantAdapter()
    val assistantIntegrations = AssistantIntegrations(
        appScope, repository, preferences, voiceAssistantAdapter, logger, httpClient, platform.assistantIntents,
    )

    // ------------------------------------------------------------------ Phase 3: dashboards, editors, developer tools

    /** The app's own entity layer for backends without one (see [com.homecore.smarthome.hub.AppWorkspace]). */
    val workspace by lazy {
        com.homecore.smarthome.hub.AppWorkspace(
            scope = appScope,
            store = preferences.asKeyValueStore(),
            devices = repository.devices,
            send = { repository.sendCommand(it) },
            notify = { notifications.tryEmit(it) },
        )
    }
    private val localHubDashboards by lazy {
        com.homecore.smarthome.dashboard.DashboardStore(
            com.homecore.smarthome.hub.PrefixedKeyValueStore(preferences.asKeyValueStore(), "localhub."),
        )
    }

    private val serverHubApi by lazy { com.homecore.smarthome.hub.ServerHubApi(serverRepository) }
    private var localHubApiCache: Pair<com.homecore.smarthome.entity.EntityRuntime, com.homecore.smarthome.hub.LocalHubApi>? = null

    /**
     * What the active backend offers to the dashboard / automation / helper / developer-tools screens.
     * The app workspace runs only while it is the active hub; other hubs stop it. Each hub is one cached instance.
     */
    fun hubFor(backend: BackendType, mock: Boolean): com.homecore.smarthome.hub.HubApi {
        if (!mock && backend == BackendType.HOMECORE_SERVER) {
            workspace.stop()
            return serverHubApi
        }
        val rt = localHubRepository.entityRuntime
        if (!mock && backend == BackendType.LOCAL_HUB && rt != null) {
            workspace.stop()
            localHubApiCache?.takeIf { it.first === rt }?.let { return it.second }
            val api = com.homecore.smarthome.hub.LocalHubApi(rt, localHubRepository.automationSystem, localHubDashboards)
            localHubApiCache = rt to api
            return api
        }
        workspace.start()
        return workspace.api
    }

    val hub: kotlinx.coroutines.flow.StateFlow<com.homecore.smarthome.hub.HubApi> by lazy {
        combine(preferences.hubConfig, preferences.isMockModeEnabled) { cfg, mock -> cfg.backend to mock }
            .distinctUntilChanged()
            .map { (backend, mock) -> hubFor(backend, mock) }
            .stateIn(appScope, SharingStarted.Eagerly, hubFor(preferences.hubConfig.value.backend, preferences.isMockModeEnabled.value))
    }
}
