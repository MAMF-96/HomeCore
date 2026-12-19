package com.homecore.smarthome.repository

import com.homecore.smarthome.debug.DebugLogger
import com.homecore.smarthome.debug.LogChannel
import com.homecore.smarthome.debug.LogDirection
import com.homecore.smarthome.model.AutomationRule
import com.homecore.smarthome.model.CommandFailedException
import com.homecore.smarthome.model.ConnectionState
import com.homecore.smarthome.model.DeviceCommand
import com.homecore.smarthome.model.DeviceType
import com.homecore.smarthome.model.DiscoveredDevice
import com.homecore.smarthome.model.Protocol
import com.homecore.smarthome.model.RepositorySource
import com.homecore.smarthome.model.RoomId
import com.homecore.smarthome.model.SmartDevice
import com.homecore.smarthome.model.SmartScene
import com.homecore.smarthome.model.apply
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlin.math.round
import kotlin.random.Random

/**
 * Fully offline repository. Latency and error injection are read live from
 * [latencyMs] / [failRandomly] so Developer Mode sliders apply instantly.
 */
class MockSmartHomeRepository(
    private val scope: CoroutineScope,
    private val logger: DebugLogger,
    private val latencyMs: () -> Long,
    private val failRandomly: () -> Boolean,
    notify: (String) -> Unit = {},
    private val random: Random = Random.Default,
) : SmartHomeRepository {

    override val source = RepositorySource.MOCK
    private val json = Json { encodeDefaults = false }
    private val prettyJson = Json { prettyPrint = true; encodeDefaults = false }

    private val _devices = MutableStateFlow(SeedData.devices)
    override val devices: StateFlow<List<SmartDevice>> = _devices.asStateFlow()

    private val _scenes = MutableStateFlow(SeedData.scenes)
    override val scenes: StateFlow<List<SmartScene>> = _scenes.asStateFlow()

    private val _automations = MutableStateFlow(SeedData.automations)
    override val automations: StateFlow<List<AutomationRule>> = _automations.asStateFlow()

    private val _connection = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    override val connectionState: StateFlow<ConnectionState> = _connection.asStateFlow()

    private var simulationJob: Job? = null

    private val engine = com.homecore.smarthome.automation.AutomationEngine(
        scope = scope,
        logger = logger,
        devices = devices,
        rules = { _automations.value },
        send = { sendCommand(it) },
        runScene = { runScene(it) },
        onTriggered = { id, t -> _automations.update { l -> l.map { if (it.id == id) it.copy(lastTriggeredMillis = t) else it } } },
        notify = { msg -> logger.log(LogChannel.SYSTEM, LogDirection.INFO, "🔔 $msg", source = RepositorySource.MOCK); notify(msg) },
    )

    override suspend fun connect() {
        _connection.value = ConnectionState.Connecting
        simulateNetwork()
        _connection.value = ConnectionState.Connected(source)
        logger.log(LogChannel.SYSTEM, LogDirection.INFO, "Mock hub online (${_devices.value.size} devices)", source = source)
        startSimulation()
        engine.start()
    }

    override suspend fun disconnect() {
        simulationJob?.cancel()
        simulationJob = null
        engine.stop()
        _connection.value = ConnectionState.Disconnected
    }

    override suspend fun refresh(): Result<Unit> = runCatching {
        simulateNetwork(); maybeFail("refresh")
        logger.log(LogChannel.HTTP, LogDirection.IN, "GET /devices → 200 (${_devices.value.size})", source = source)
    }

    override suspend fun sendCommand(command: DeviceCommand): Result<SmartDevice> = runCatching {
        val payload = json.encodeToString(DeviceCommand.serializer(), command)
        logger.log(LogChannel.MQTT, LogDirection.OUT, "PUB homecore/v1/${command.deviceId}/set", payload, source)
        val elapsed = simulateNetwork()
        maybeFail("command ${command.deviceId}")
        var updated: SmartDevice? = null
        _devices.update { list ->
            list.map { d ->
                if (d.id != command.deviceId) d else {
                    if (!d.isControllable) throw CommandFailedException("${d.name} is read-only")
                    if (!d.isOnline) throw CommandFailedException("${d.name} is offline")
                    d.apply(command).withSimulatedPower().also { updated = it }
                }
            }
        }
        val result = updated ?: throw CommandFailedException("Unknown device ${command.deviceId}")
        logger.log(LogChannel.MQTT, LogDirection.IN, "ACK homecore/v1/${command.deviceId}/state",
            json.encodeToString(SmartDevice.serializer(), result), source, elapsed)
        result
    }

    override suspend fun runScene(sceneId: String): Result<Unit> = runCatching {
        val scene = _scenes.value.firstOrNull { it.id == sceneId } ?: throw CommandFailedException("Unknown scene $sceneId")
        logger.log(LogChannel.SYSTEM, LogDirection.OUT, "Run scene '${scene.name}' (${scene.commands.size} cmds)", source = source)
        simulateNetwork(); maybeFail("scene $sceneId")
        _devices.update { list ->
            list.map { d -> scene.commands.filter { it.deviceId == d.id }.fold(d) { acc, c -> acc.apply(c) }.withSimulatedPower() }
        }
    }

    override suspend fun setAutomationEnabled(ruleId: String, enabled: Boolean): Result<Unit> = runCatching {
        simulateNetwork()
        _automations.update { list -> list.map { if (it.id == ruleId) it.copy(enabled = enabled) else it } }
    }

    override suspend fun saveAutomation(rule: AutomationRule): Result<Unit> = runCatching {
        simulateNetwork(); maybeFail("save automation")
        _automations.update { list -> if (list.any { it.id == rule.id }) list.map { if (it.id == rule.id) rule else it } else list + rule }
        logger.log(LogChannel.HTTP, LogDirection.OUT, "Saved automation '${rule.name}'",
            prettyJson.encodeToString(AutomationRule.serializer(), rule), source)
    }

    override suspend fun deleteAutomation(ruleId: String): Result<Unit> = runCatching {
        simulateNetwork()
        _automations.update { list -> list.filterNot { it.id == ruleId } }
    }

    override suspend fun triggerAutomation(ruleId: String): Result<Unit> = runCatching {
        simulateNetwork(); maybeFail("trigger $ruleId")
        engine.runNow(ruleId)
    }

    override val supportsEditing: Boolean get() = true

    override suspend fun updateDevice(id: String, name: String?, room: RoomId?): Result<Unit> = runCatching {
        _devices.update { l -> l.map { if (it.id != id) it else it.copy(name = name ?: it.name, nameAr = name ?: it.nameAr, room = room ?: it.room) } }
    }

    override suspend fun saveScene(scene: SmartScene): Result<Unit> = runCatching {
        _scenes.update { l -> if (l.any { it.id == scene.id }) l.map { if (it.id == scene.id) scene else it } else l + scene }
    }

    override suspend fun deleteScene(sceneId: String): Result<Unit> = runCatching {
        _scenes.update { l -> l.filterNot { it.id == sceneId } }
    }

    override fun discover(): Flow<DiscoveredDevice> = flow {
        logger.log(LogChannel.SYSTEM, LogDirection.OUT, "mDNS + MQTT discovery broadcast", source = source)
        val candidates = listOf(
            DiscoveredDevice("new_plug_${random.nextInt(1000)}", "Sonoff S26 Plug", DeviceType.SWITCH, Protocol.WIFI, "192.168.1.${70 + random.nextInt(20)}", -48),
            DiscoveredDevice("new_bulb_${random.nextInt(1000)}", "RGB Bulb A19", DeviceType.LIGHT, Protocol.MATTER, "192.168.1.${90 + random.nextInt(20)}", -61),
            DiscoveredDevice("new_sensor_${random.nextInt(1000)}", "TH Sensor Zigbee", DeviceType.SENSOR, Protocol.MQTT, "zigbee:0x${random.nextInt(0x1000, 0xFFFF).toString(16)}", -72),
            DiscoveredDevice("new_ac_${random.nextInt(1000)}", "Split AC IR Bridge", DeviceType.AC, Protocol.LAN, "192.168.1.${110 + random.nextInt(20)}", -55),
        )
        for (c in candidates) {
            delay(600L + random.nextLong(900))
            logger.log(LogChannel.SYSTEM, LogDirection.IN, "Found ${c.name} @ ${c.address}", source = source)
            emit(c)
        }
    }

    override suspend fun pair(device: DiscoveredDevice, room: RoomId): Result<SmartDevice> = runCatching {
        simulateNetwork(); maybeFail("pair ${device.id}")
        val new = SmartDevice(
            id = device.id, name = device.name, nameAr = device.name, room = room, type = device.type,
            protocol = device.protocol, ipAddress = device.address,
            powerWatts = if (device.type == DeviceType.SWITCH) 0.0 else null,
            brightness = if (device.type == DeviceType.LIGHT) 80 else null,
            colorTempKelvin = if (device.type == DeviceType.LIGHT) 4000 else null,
            rgbHex = if (device.type == DeviceType.LIGHT) "#FFFFFF" else null,
            targetTempC = if (device.type == DeviceType.AC) 24 else null,
            ambientTempC = if (device.type == DeviceType.AC) 26.0 else null,
            acMode = if (device.type == DeviceType.AC) com.homecore.smarthome.model.AcMode.AUTO else null,
            temperatureC = if (device.type == DeviceType.SENSOR) 24.0 else null,
            humidityPercent = if (device.type == DeviceType.SENSOR) 50 else null,
            batteryPercent = if (device.type == DeviceType.SENSOR) 100 else null,
        )
        _devices.update { it.filterNot { d -> d.id == new.id } + new }
        logger.log(LogChannel.SYSTEM, LogDirection.INFO, "Paired ${new.name} → ${room.labelEn}", source = source)
        new
    }

    override suspend fun ping(): Result<Long> = runCatching {
        val t = simulateNetwork(); maybeFail("ping"); t
    }

    // --- simulation ---------------------------------------------------------------------

    private suspend fun simulateNetwork(): Long {
        val base = latencyMs()
        val jitter = if (base > 0) random.nextLong(0, (base / 5).coerceAtLeast(1)) else 0
        delay(base + jitter)
        return base + jitter
    }

    private fun maybeFail(what: String) {
        if (failRandomly() && random.nextFloat() < 0.4f) {
            val reasons = listOf("Timeout waiting for ACK", "Device busy (409)", "Hub returned 503", "MQTT QoS1 not acknowledged")
            val reason = reasons.random(random)
            logger.log(LogChannel.SYSTEM, LogDirection.ERROR, "Simulated failure: $what — $reason", source = source)
            throw CommandFailedException(reason)
        }
    }

    private fun startSimulation() {
        simulationJob?.cancel()
        simulationJob = scope.launch {
            while (isActive) {
                delay(3_000)
                _devices.update { list -> list.map { it.tick() } }
            }
        }
    }

    private fun SmartDevice.tick(): SmartDevice = when (type) {
        DeviceType.SENSOR -> copy(
            temperatureC = ((temperatureC ?: 24.0) + random.nextDouble(-0.3, 0.3)).coerceIn(15.0, 40.0).round1(),
            humidityPercent = ((humidityPercent ?: 50) + random.nextInt(-1, 2)).coerceIn(20, 90),
        )
        DeviceType.SWITCH -> withSimulatedPower(jitter = true)
        DeviceType.AC -> {
            val ambient = ambientTempC ?: 26.0
            val target = (targetTempC ?: 24).toDouble()
            val next = if (isOn && acMode != com.homecore.smarthome.model.AcMode.FAN) ambient + (target - ambient) * 0.08 else ambient + random.nextDouble(-0.05, 0.1)
            copy(ambientTempC = next.round1())
        }
        DeviceType.LIGHT, DeviceType.CAMERA -> this
    }

    private fun SmartDevice.withSimulatedPower(jitter: Boolean = false): SmartDevice {
        if (type != DeviceType.SWITCH) return this
        if (!isOn) return copy(powerWatts = 0.0)
        val nominal = when {
            id.contains("kettle") -> 1850.0
            id.contains("coffee") -> 950.0
            id.contains("tv") -> 86.0
            else -> 40.0
        }
        val w = if (jitter) nominal * random.nextDouble(0.93, 1.07) else nominal
        return copy(powerWatts = w.round1())
    }
}

private fun Double.round1() = round(this * 10) / 10
