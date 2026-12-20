package com.homecore.smarthome.entity

import com.homecore.smarthome.integration.Integration
import com.homecore.smarthome.model.DeviceCommand
import com.homecore.smarthome.model.IntegrationConfig
import com.homecore.smarthome.model.IntegrationHealth
import com.homecore.smarthome.model.IntegrationKind
import com.homecore.smarthome.model.SmartDevice
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.datetime.Instant
import kotlin.time.Duration.Companion.seconds

class FakeTime(var now: Instant = Instant.parse("2026-01-01T00:00:00Z")) : TimeSource {
    override fun now(): Instant = now
    fun advance() { now += 1.seconds }
}

class FakeIntegration(id: String, initial: List<SmartDevice> = emptyList()) : Integration {
    override val config = IntegrationConfig(id = id, kind = IntegrationKind.MQTT, name = "Fake $id", host = "127.0.0.1")
    override val devices = MutableStateFlow(initial)
    override val health: StateFlow<IntegrationHealth> = MutableStateFlow(IntegrationHealth.Online)
    val sent = mutableListOf<DeviceCommand>()
    var failWith: String? = null

    override fun start(scope: CoroutineScope) = Unit
    override suspend fun stop() = Unit
    override suspend fun ping(): Result<Long> = Result.success(1)
    override suspend fun send(device: SmartDevice, command: DeviceCommand): Result<Unit> {
        failWith?.let { return Result.failure(IllegalStateException(it)) }
        sent += command
        return Result.success(Unit)
    }
}
