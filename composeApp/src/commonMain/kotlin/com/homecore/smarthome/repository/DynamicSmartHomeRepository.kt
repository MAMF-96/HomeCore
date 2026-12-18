package com.homecore.smarthome.repository

import com.homecore.smarthome.debug.DebugLogger
import com.homecore.smarthome.debug.LogChannel
import com.homecore.smarthome.debug.LogDirection
import com.homecore.smarthome.model.AutomationRule
import com.homecore.smarthome.model.ConnectionState
import com.homecore.smarthome.model.DeviceCommand
import com.homecore.smarthome.model.DiscoveredDevice
import com.homecore.smarthome.model.RepositorySource
import com.homecore.smarthome.model.RoomId
import com.homecore.smarthome.model.SmartDevice
import com.homecore.smarthome.model.SmartScene
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Delegates to [mock] or [live] depending on [useMock]. Flipping the Mock Mode toggle
 * disconnects the old source, connects the new one, and every exposed StateFlow switches
 * over via flatMapLatest — no app restart needed.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DynamicSmartHomeRepository(
    private val scope: CoroutineScope,
    private val mock: SmartHomeRepository,
    private val live: SmartHomeRepository,
    useMock: StateFlow<Boolean>,
    private val logger: DebugLogger,
) : SmartHomeRepository {

    private val switchMutex = Mutex()

    val active: StateFlow<SmartHomeRepository> = useMock
        .map { if (it) mock else live }
        .distinctUntilChanged()
        .stateIn(scope, SharingStarted.Eagerly, if (useMock.value) mock else live)

    override val source: RepositorySource get() = active.value.source

    override val devices: StateFlow<List<SmartDevice>> = follow { it.devices }
    override val scenes: StateFlow<List<SmartScene>> = follow { it.scenes }
    override val automations: StateFlow<List<AutomationRule>> = follow { it.automations }
    override val connectionState: StateFlow<ConnectionState> = follow { it.connectionState }

    init {
        scope.launch {
            var previous: SmartHomeRepository? = null
            active.collect { next ->
                switchMutex.withLock {
                    previous?.disconnect()
                    logger.log(LogChannel.SYSTEM, LogDirection.INFO, "Data source → ${next.source}", source = next.source)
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
    override fun discover(): Flow<DiscoveredDevice> = active.value.discover()
    override suspend fun pair(device: DiscoveredDevice, room: RoomId) = active.value.pair(device, room)
    override suspend fun ping() = active.value.ping()
}
