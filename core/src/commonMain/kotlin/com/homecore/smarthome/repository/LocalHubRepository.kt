package com.homecore.smarthome.repository

import com.homecore.smarthome.automation.AutomationEngine
import com.homecore.smarthome.debug.DebugLogger
import com.homecore.smarthome.debug.LogChannel
import com.homecore.smarthome.debug.LogDirection
import com.homecore.smarthome.entity.EntityRuntime
import com.homecore.smarthome.entity.EntityState
import com.homecore.smarthome.entity.LegacyIntegrationBridge
import com.homecore.smarthome.entity.ServiceTarget
import com.homecore.smarthome.integration.Integration
import com.homecore.smarthome.integration.LanScanner
import com.homecore.smarthome.integration.camera.CameraIntegration
import com.homecore.smarthome.integration.camera.runCatchingCancellable
import com.homecore.smarthome.integration.camera.v720.V720Integration
import com.homecore.smarthome.integration.camera.pv.PvIntegration
import com.homecore.smarthome.integration.http.EspHomeIntegration
import com.homecore.smarthome.integration.http.ShellyIntegration
import com.homecore.smarthome.integration.http.TasmotaHttpIntegration
import com.homecore.smarthome.integration.mqtt.MqttIntegration
import com.homecore.smarthome.model.AutomationRule
import com.homecore.smarthome.model.CommandFailedException
import com.homecore.smarthome.model.ConnectionState
import com.homecore.smarthome.model.DeviceCommand
import com.homecore.smarthome.model.DeviceOverride
import com.homecore.smarthome.model.DiscoveredDevice
import com.homecore.smarthome.model.DEFAULT_ONVIF_PATH
import com.homecore.smarthome.model.IntegrationConfig
import com.homecore.smarthome.model.IntegrationHealth
import com.homecore.smarthome.model.IntegrationKind
import com.homecore.smarthome.model.IntegrationStatus
import com.homecore.smarthome.model.LocalHubState
import com.homecore.smarthome.model.RepositorySource
import com.homecore.smarthome.model.RoomId
import com.homecore.smarthome.model.SmartDevice
import com.homecore.smarthome.model.SmartScene
import com.homecore.smarthome.model.apply
import com.homecore.smarthome.platform.localIpv4
import com.homecore.smarthome.storage.PreferencesStorage
import com.homecore.smarthome.storage.asKeyValueStore
import io.ktor.client.HttpClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlin.random.Random

/**
 * Standalone hub: the app itself is the smart-home server. It speaks MQTT (Zigbee2MQTT, Tasmota,
 * HA-discovery devices), Shelly, Tasmota and ESPHome directly, keeps scenes/automations/rooms on
 * the device and runs automations locally. No Home Assistant, no cloud.
 *
 * With [useEntityLayer] (off by default) the integrations also run on the entity layer
 * ([EntityRuntime] + [LegacyIntegrationBridge]): [entities] is filled, [devices] is projected from the
 * entities and commands go through the standard services (`light.turn_on`, `climate.set_temperature`…).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LocalHubRepository(
    private val scope: CoroutineScope,
    private val logger: DebugLogger,
    private val storage: PreferencesStorage,
    private val http: HttpClient,
    /** Run the hub on the entity layer (Phase 0 preview; off by default). */
    private val useEntityLayer: Boolean = false,
    private val notify: (String) -> Unit,
) : SmartHomeRepository {

    override val source = RepositorySource.LIVE
    override val supportsEditing: Boolean get() = true

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }
    private val state = MutableStateFlow(load())
    private val running = MutableStateFlow<Map<String, Integration>>(emptyMap())
    private val lifecycle = Mutex()
    private var hubScope: CoroutineScope? = null

    private val rawDevices: StateFlow<List<SmartDevice>> = running.flatMapLatest { m ->
        if (m.isEmpty()) flowOf(emptyList())
        else combine(m.values.map { it.devices }) { lists -> lists.flatMap { it } }
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    /** Entity layer (null unless [useEntityLayer]); registries persist in the same storage as the hub state. */
    val entityRuntime: EntityRuntime? = if (useEntityLayer) EntityRuntime(storage.asKeyValueStore(), onWarning = { logger.log(LogChannel.SYSTEM, LogDirection.INFO, it, source = source) }) else null
    private val bridge: LegacyIntegrationBridge? = entityRuntime?.let {
        LegacyIntegrationBridge(scope, running, it.states, it.registries, it.services).also { b -> b.start() }
    }

    override val entities: StateFlow<Map<String, EntityState>> = entityRuntime?.states?.states ?: super.entities

    override val devices: StateFlow<List<SmartDevice>> = combine(bridge?.devices ?: rawDevices, state) { list, st ->
        list.mapNotNull { d ->
            val o = st.overrides[d.id] ?: return@mapNotNull d
            if (o.hidden) null else d.copy(name = o.name ?: d.name, nameAr = o.name ?: d.nameAr, room = o.room ?: d.room)
        }
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    override val scenes: StateFlow<List<SmartScene>> = state.map { it.scenes }.stateIn(scope, SharingStarted.Eagerly, state.value.scenes)
    override val automations: StateFlow<List<AutomationRule>> = state.map { it.automations }.stateIn(scope, SharingStarted.Eagerly, state.value.automations)

    /** Health of every configured integration (stopped ones included) for the Integrations screen. */
    val integrations: StateFlow<List<IntegrationStatus>> = combine(
        state.map { it.integrations },
        running.flatMapLatest { m ->
            if (m.isEmpty()) flowOf(emptyMap())
            else combine(m.values.map { i -> combine(i.health, i.devices) { h, d -> i.config.id to (h to d.size) } }) { it.toMap() }
        },
    ) { configs, live ->
        configs.map { c -> live[c.id]?.let { (h, n) -> IntegrationStatus(c, h, n) } ?: IntegrationStatus(c, IntegrationHealth.Stopped, 0) }
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    private val active = MutableStateFlow(false)

    override val connectionState: StateFlow<ConnectionState> = combine(active, integrations) { on, list ->
        val enabled = list.filter { it.config.enabled }
        when {
            !on -> ConnectionState.Disconnected
            enabled.isEmpty() || enabled.any { it.health == IntegrationHealth.Online } -> ConnectionState.Connected(source)
            enabled.all { it.health is IntegrationHealth.Failed } ->
                ConnectionState.Error(enabled.joinToString(" · ") { "${it.config.name}: ${(it.health as IntegrationHealth.Failed).message}" })
            else -> ConnectionState.Connecting
        }
    }.stateIn(scope, SharingStarted.Eagerly, ConnectionState.Disconnected)

    private val engine = AutomationEngine(
        scope = scope,
        logger = logger,
        devices = devices,
        rules = { state.value.automations },
        send = { sendCommand(it) },
        runScene = { runScene(it) },
        onTriggered = { id, t -> mutate { s -> s.copy(automations = s.automations.map { if (it.id == id) it.copy(lastTriggeredMillis = t) else it }) } },
        notify = { msg -> logger.log(LogChannel.SYSTEM, LogDirection.INFO, "🔔 $msg", source = source); notify(msg) },
    )

    // ------------------------------------------------------------------ lifecycle

    override suspend fun connect() = lifecycle.withLock {
        if (active.value) return@withLock
        val hs = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext.job)).also { hubScope = it }
        active.value = true
        state.value.integrations.filter { it.enabled }.forEach { startIntegration(it, hs) }
        engine.start()
        logger.log(LogChannel.SYSTEM, LogDirection.INFO, "Local hub online · ${running.value.size} integrations", source = source)
    }

    override suspend fun disconnect() = lifecycle.withLock {
        engine.stop()
        running.value.values.forEach { it.stop() }
        running.value = emptyMap()
        hubScope?.cancel(); hubScope = null
        active.value = false
    }

    private fun create(c: IntegrationConfig): Integration = when (c.kind) {
        IntegrationKind.MQTT -> MqttIntegration(c, logger)
        IntegrationKind.SHELLY -> ShellyIntegration(c, logger, http)
        IntegrationKind.TASMOTA -> TasmotaHttpIntegration(c, logger, http)
        IntegrationKind.ESPHOME -> EspHomeIntegration(c, logger, http)
        IntegrationKind.CAMERA -> CameraIntegration(c, logger, http)
        IntegrationKind.V720 -> V720Integration(c, logger)
        IntegrationKind.PV_NOVATEK -> PvIntegration(c, logger, http)
    }

    private fun startIntegration(c: IntegrationConfig, hs: CoroutineScope) {
        val i = create(c)
        running.update { it + (c.id to i) }
        i.start(hs)
    }

    private suspend fun stopIntegration(id: String) {
        running.value[id]?.stop()
        running.update { it - id }
    }

    // ------------------------------------------------------------------ integration management

    /** The configured integrations right now (synchronous; [integrations] follows asynchronously with health). */
    fun integrationConfigs(): List<IntegrationConfig> = state.value.integrations

    suspend fun addIntegration(c: IntegrationConfig): IntegrationConfig {
        val cfg = c.copy(id = c.id.ifBlank { newId(c.kind.name.lowercase()) })
        mutate { s -> s.copy(integrations = s.integrations.filterNot { it.id == cfg.id } + cfg) }
        lifecycle.withLock {
            stopIntegration(cfg.id)
            hubScope?.let { if (cfg.enabled) startIntegration(cfg, it) }
        }
        logger.log(LogChannel.SYSTEM, LogDirection.INFO, "Integration ${cfg.kind.label} @ ${cfg.host} saved", source = source)
        return cfg
    }

    suspend fun removeIntegration(id: String) {
        lifecycle.withLock { stopIntegration(id) }
        entityRuntime?.registries?.removeIntegration(id)
        mutate { s -> s.copy(integrations = s.integrations.filterNot { it.id == id }, overrides = s.overrides.filterKeys { !it.startsWith("$id:") }) }
    }

    suspend fun setIntegrationEnabled(id: String, enabled: Boolean) {
        val c = state.value.integrations.firstOrNull { it.id == id } ?: return
        addIntegration(c.copy(enabled = enabled))
    }

    // ------------------------------------------------------------------ SmartHomeRepository

    override suspend fun refresh(): Result<Unit> = runCatching {
        lifecycle.withLock {
            val hs = hubScope ?: return@withLock
            running.value.filter { it.value.health.value is IntegrationHealth.Failed }.forEach { (id, i) ->
                stopIntegration(id); startIntegration(i.config, hs)
            }
        }
    }

    override suspend fun sendCommand(command: DeviceCommand): Result<SmartDevice> = runCatching {
        val device = devices.value.firstOrNull { it.id == command.deviceId } ?: throw CommandFailedException("Unknown device ${command.deviceId}")
        if (!device.isControllable && command.cameraAction == null) throw CommandFailedException("${device.name} is read-only")
        if (!device.isOnline) throw CommandFailedException("${device.name} is offline")
        val integration = running.value[device.id.substringBefore(':')] ?: throw CommandFailedException("Integration for ${device.name} is stopped")
        if (bridge != null && entityRuntime != null) {
            val (domain, service, data) = LegacyIntegrationBridge.serviceCallFor(device, command)
                ?: throw CommandFailedException("${device.name}: nothing to do")
            val entityId = bridge.mainEntityOf(device.id) ?: throw CommandFailedException("${device.name} has no entity")
            entityRuntime.services.call(domain, service, data, ServiceTarget.entities(entityId)).getOrThrow()
        } else {
            integration.send(device, command).getOrElse { throw CommandFailedException("${device.name}: ${it.message}") }
        }
        device.apply(command)
    }

    override suspend fun runScene(sceneId: String): Result<Unit> = runCatching {
        val scene = state.value.scenes.firstOrNull { it.id == sceneId } ?: throw CommandFailedException("Unknown scene")
        logger.log(LogChannel.SYSTEM, LogDirection.OUT, "Run scene '${scene.name}' (${scene.commands.size} cmds)", source = source)
        val failed = scene.commands.mapNotNull { c -> sendCommand(c).exceptionOrNull()?.message }
        if (failed.isNotEmpty() && failed.size == scene.commands.size) throw CommandFailedException(failed.first())
    }

    override suspend fun setAutomationEnabled(ruleId: String, enabled: Boolean): Result<Unit> = runCatching {
        mutate { s -> s.copy(automations = s.automations.map { if (it.id == ruleId) it.copy(enabled = enabled) else it }) }
    }

    override suspend fun saveAutomation(rule: AutomationRule): Result<Unit> = runCatching {
        mutate { s -> s.copy(automations = s.automations.filterNot { it.id == rule.id } + rule.copy(readOnlyReason = null)) }
    }

    override suspend fun deleteAutomation(ruleId: String): Result<Unit> = runCatching {
        mutate { s -> s.copy(automations = s.automations.filterNot { it.id == ruleId }) }
    }

    override suspend fun triggerAutomation(ruleId: String): Result<Unit> = runCatching { engine.runNow(ruleId) }

    override fun discover(): Flow<DiscoveredDevice> {
        val configured = state.value.integrations.map { it.host }.toSet()
        val subnets = (listOfNotNull(localIpv4()) + configured).mapNotNull { LanScanner.subnetOf(it) }.toSet()
            .ifEmpty { setOf("192.168.1", "192.168.0") }
        logger.log(LogChannel.SYSTEM, LogDirection.OUT, "LAN scan ${subnets.joinToString { "$it.0/24" }}", source = source)
        return LanScanner(http).scan(subnets).let { f ->
            f.onEach { logger.log(LogChannel.SYSTEM, LogDirection.IN, "Found ${it.name} @ ${it.address.substringAfter("://")}", source = source) }
        }.let { f -> kotlinx.coroutines.flow.flow { f.collect { d -> if (LanScanner.parseAddress(d.address)?.second?.let { LanScanner.parseTarget(it).host } !in configured) emit(d) } } }
    }

    override suspend fun pair(device: DiscoveredDevice, room: RoomId): Result<SmartDevice> = runCatchingCancellable {
        val (kind, target) = LanScanner.parseAddress(device.address) ?: throw CommandFailedException("Unsupported device")
        // Cameras found by ONVIF WS-Discovery may live on a non-80 port / non-standard path: `camera://ip:port/path`.
        val t = LanScanner.parseTarget(target)
        val host = t.host
        val cfg = addIntegration(IntegrationConfig(
            id = "", kind = kind, name = device.name.substringAfter("· ").ifBlank { kind.label }, host = host,
            port = t.port ?: kind.defaultPort, onvifPath = t.path ?: DEFAULT_ONVIF_PATH,
        ))
        val first = withTimeoutOrNull(if (kind == IntegrationKind.CAMERA) 20_000 else 10_000) {
            rawDevices.first { list -> list.any { it.id.startsWith(cfg.id + ":") } }
        }?.filter { it.id.startsWith(cfg.id + ":") }
            ?: throw CommandFailedException("${kind.label} @ $host added, but no devices answered yet")
        if (room != RoomId.ALL) mutate { s -> s.copy(overrides = s.overrides + first.associate { it.id to (s.overrides[it.id] ?: DeviceOverride()).copy(room = room) }) }
        first.first().copy(room = room)
    }

    override suspend fun ping(): Result<Long> = runCatching {
        val results = running.value.values.map { it.ping() }
        results.mapNotNull { it.getOrNull() }.maxOrNull()
            ?: results.firstOrNull()?.exceptionOrNull()?.let { throw it }
            ?: 0L
    }

    override suspend fun updateDevice(id: String, name: String?, room: RoomId?): Result<Unit> = runCatching {
        mutate { s ->
            val cur = s.overrides[id] ?: DeviceOverride()
            s.copy(overrides = s.overrides + (id to cur.copy(name = name?.ifBlank { null } ?: cur.name, room = room ?: cur.room)))
        }
    }

    override suspend fun saveScene(scene: SmartScene): Result<Unit> = runCatching {
        mutate { s -> s.copy(scenes = s.scenes.filterNot { it.id == scene.id } + scene) }
    }

    override suspend fun deleteScene(sceneId: String): Result<Unit> = runCatching {
        mutate { s -> s.copy(scenes = s.scenes.filterNot { it.id == sceneId }) }
    }

    // ------------------------------------------------------------------ persistence

    private fun mutate(f: (LocalHubState) -> LocalHubState) {
        val next = state.updateAndGetCompat(f)
        storage.writeBlob(KEY, json.encodeToString(LocalHubState.serializer(), next))
    }

    private fun load(): LocalHubState = storage.readBlob(KEY)
        ?.let { runCatching { json.decodeFromString(LocalHubState.serializer(), it) }.getOrNull() }
        ?: LocalHubState()

    private fun newId(prefix: String): String {
        val taken = state.value.integrations.map { it.id }.toSet()
        while (true) {
            val id = prefix + Random.nextLong(0, Long.MAX_VALUE).toString(36).take(8)
            if (id !in taken) return id
        }
    }

    companion object {
        const val KEY = "local_hub_state_json"
    }
}

private fun <T> MutableStateFlow<T>.updateAndGetCompat(f: (T) -> T): T {
    while (true) {
        val prev = value
        val next = f(prev)
        if (compareAndSet(prev, next)) return next
    }
}
