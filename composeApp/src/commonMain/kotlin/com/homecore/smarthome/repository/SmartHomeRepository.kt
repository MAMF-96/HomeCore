package com.homecore.smarthome.repository

import com.homecore.smarthome.model.AutomationRule
import com.homecore.smarthome.model.ConnectionState
import com.homecore.smarthome.model.DeviceCommand
import com.homecore.smarthome.model.DiscoveredDevice
import com.homecore.smarthome.model.RepositorySource
import com.homecore.smarthome.model.SmartDevice
import com.homecore.smarthome.model.SmartScene
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

interface SmartHomeRepository {
    val source: RepositorySource
    val devices: StateFlow<List<SmartDevice>>
    val scenes: StateFlow<List<SmartScene>>
    val automations: StateFlow<List<AutomationRule>>
    val connectionState: StateFlow<ConnectionState>

    /** Called when this repository becomes the active source. */
    suspend fun connect()

    /** Called when another source takes over. Must release sockets / jobs. */
    suspend fun disconnect()

    suspend fun refresh(): Result<Unit>
    suspend fun sendCommand(command: DeviceCommand): Result<SmartDevice>
    suspend fun runScene(sceneId: String): Result<Unit>
    suspend fun setAutomationEnabled(ruleId: String, enabled: Boolean): Result<Unit>
    suspend fun saveAutomation(rule: AutomationRule): Result<Unit>
    suspend fun deleteAutomation(ruleId: String): Result<Unit>
    /** Runs the actions now, skipping triggers and conditions. */
    suspend fun triggerAutomation(ruleId: String): Result<Unit>

    /** Emits devices as they are found; completes when the scan finishes. */
    fun discover(): Flow<DiscoveredDevice>
    suspend fun pair(device: DiscoveredDevice, room: com.homecore.smarthome.model.RoomId): Result<SmartDevice>

    /** Returns round-trip latency in ms. */
    suspend fun ping(): Result<Long>

    /** True when scenes and device names/rooms can be edited from the app. */
    val supportsEditing: Boolean get() = false
    suspend fun updateDevice(id: String, name: String?, room: com.homecore.smarthome.model.RoomId?): Result<Unit> = unsupported()
    suspend fun saveScene(scene: SmartScene): Result<Unit> = unsupported()
    suspend fun deleteScene(sceneId: String): Result<Unit> = unsupported()
}

private fun unsupported(): Result<Unit> = Result.failure(UnsupportedOperationException("Not supported by this backend"))
