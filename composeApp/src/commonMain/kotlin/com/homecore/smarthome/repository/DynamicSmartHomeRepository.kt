package com.homecore.smarthome.repository

import com.homecore.smarthome.debug.DebugLogger
import com.homecore.smarthome.debug.LogChannel
import com.homecore.smarthome.debug.LogDirection
import com.homecore.smarthome.model.AutomationRule
import com.homecore.smarthome.model.BackendType
import com.homecore.smarthome.model.ConnectionState
import com.homecore.smarthome.model.DeviceCommand
import com.homecore.smarthome.model.DiscoveredDevice
import com.homecore.smarthome.model.HubConfig
import com.homecore.smarthome.model.RepositorySource
import com.homecore.smarthome.model.RoomId
import com.homecore.smarthome.model.SmartDevice
import com.homecore.smarthome.model.SmartScene
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Delegates to the Mock repository or to the live backend chosen in Hub settings
 * (HomeCore Hub or Home Assistant). Flipping Mock Mode, switching backend, or editing the hub
 * address disconnects the old source and connects the new one; every exposed StateFlow follows
 * via flatMapLatest — no app restart.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DynamicSmartHomeRepository(
    private val scope: CoroutineScope,
    private val mock: SmartHomeRepository,
    private val liveBackends: Map<BackendType, SmartHomeRepository>,
    useMock: StateFlow<Boolean>,
    hubConfig: StateFlow<HubConfig>,
    private val logger: DebugLogger,
) : SmartHomeRepository {

    private val switchMutex = Mutex()

    private fun select(mockOn: Boolean, cfg: HubConfig) = if (mockOn) mock else liveBackends.getValue(cfg.backend)

    /** (repository, connection-relevant config) — a change of either triggers a reconnect. */
    private val target = combine(useMock, hubConfig) { m, cfg ->
        val repo = select(m, cfg)
        repo to when {
            m -> null
            cfg.backend == BackendType.LOCAL_HUB -> HubConfig(backend = BackendType.LOCAL_HUB, host = "", httpPort = 0)
            else -> cfg.copy(topicPrefix = "")
        }
    }.distinctUntilChanged()

    val active: StateFlow<SmartHomeRepository> = target.map { it.first }
        .stateIn(scope, SharingStarted.Eagerly, select(useMock.value, hubConfig.value))

    override val source: RepositorySource get() = active.value.source

    override val devices: StateFlow<List<SmartDevice>> = follow { it.devices }
    override val scenes: StateFlow<List<SmartScene>> = follow { it.scenes }
    override val automations: StateFlow<List<AutomationRule>> = follow { it.automations }
    override val connectionState: StateFlow<ConnectionState> = follow { it.connectionState }
    override val entities: StateFlow<Map<String, com.homecore.smarthome.entity.EntityState>> = follow { it.entities }

    init {
        scope.launch {
            var previous: SmartHomeRepository? = null
            target.collect { (next, cfg) ->
                switchMutex.withLock {
                    previous?.disconnect()
                    val label = when {
                        cfg == null -> "MOCK"
                        cfg.backend == BackendType.LOCAL_HUB -> cfg.backend.label
                        else -> "${cfg.backend.label} @ ${cfg.host}:${cfg.httpPort}"
                    }
                    logger.log(LogChannel.SYSTEM, LogDirection.INFO, "Data source → $label", source = next.source)
                    previous = next
                    next.connect()
                }
            }
        }
    }

    private fun <T> follow(select: (SmartHomeRepository) -> StateFlow<T>): StateFlow<T> =
        active.flatMapLatest(select).stateIn(scope, SharingStarted.Eagerly, select(active.value).value)

    override suspend fun connect() = active.value.connect()
    override suspend fun disconnect() = active.value.disconnect()
    override suspend fun refresh() = active.value.refresh()
    override suspend fun sendCommand(command: DeviceCommand) = active.value.sendCommand(command)
    override suspend fun runScene(sceneId: String) = active.value.runScene(sceneId)
    override suspend fun setAutomationEnabled(ruleId: String, enabled: Boolean) = active.value.setAutomationEnabled(ruleId, enabled)
    override suspend fun saveAutomation(rule: AutomationRule) = active.value.saveAutomation(rule)
    override suspend fun deleteAutomation(ruleId: String) = active.value.deleteAutomation(ruleId)
    override suspend fun triggerAutomation(ruleId: String) = active.value.triggerAutomation(ruleId)
    override fun discover(): Flow<DiscoveredDevice> = active.value.discover()
    override suspend fun pair(device: DiscoveredDevice, room: RoomId) = active.value.pair(device, room)
    override suspend fun ping() = active.value.ping()
    override val supportsEditing: Boolean get() = active.value.supportsEditing
    override suspend fun updateDevice(id: String, name: String?, room: RoomId?) = active.value.updateDevice(id, name, room)
    override suspend fun saveScene(scene: SmartScene) = active.value.saveScene(scene)
    override suspend fun deleteScene(sceneId: String) = active.value.deleteScene(sceneId)
}
