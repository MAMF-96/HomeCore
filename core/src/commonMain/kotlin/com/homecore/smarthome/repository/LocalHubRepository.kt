package com.homecore.smarthome.repository

import com.homecore.smarthome.automation.AutomationEngine
import com.homecore.smarthome.automation.AutomationLog
import com.homecore.smarthome.automation.AutomationSystem
import com.homecore.smarthome.automation.ExternalScene
import com.homecore.smarthome.automation.HomeLocation
import com.homecore.smarthome.automation.LegacyAutomationMigration
import com.homecore.smarthome.entity.ServiceHandler
import com.homecore.smarthome.debug.DebugLogger
import com.homecore.smarthome.debug.LogChannel
import com.homecore.smarthome.debug.LogDirection
import com.homecore.smarthome.entity.EntityRuntime
import com.homecore.smarthome.entity.EntityState
import com.homecore.smarthome.entity.LegacyIntegrationBridge
import com.homecore.smarthome.entity.ServiceTarget
import com.homecore.smarthome.integration.Integration
import com.homecore.smarthome.integration.entity.EntityIntegration
import com.homecore.smarthome.integration.LanScanner
import com.homecore.smarthome.integration.camera.CameraIntegration
import com.homecore.smarthome.integration.camera.runCatchingCancellable
import com.homecore.smarthome.integration.camera.v720.V720Integration
import com.homecore.smarthome.integration.camera.pv.PvIntegration
import com.homecore.smarthome.integration.calendar.CalendarIntegration
import com.homecore.smarthome.integration.IntegrationActions
import com.homecore.smarthome.integration.matter.MatterIntegration
import com.homecore.smarthome.integration.zwave.ZwaveIntegration
import com.homecore.smarthome.integration.net.JsonSocketFactory
import com.homecore.smarthome.integration.net.KtorJsonSocketFactory
import com.homecore.smarthome.integration.cast.CastIntegration
import com.homecore.smarthome.integration.net.asNetHttp
import com.homecore.smarthome.integration.net.normalizeFingerprint
import com.homecore.smarthome.integration.sonos.SonosIntegration
import com.homecore.smarthome.integration.weather.WeatherIntegration
import com.homecore.smarthome.integration.discovery.FoundNetworkDevice
import com.homecore.smarthome.integration.discovery.NativeDiscovery
import com.homecore.smarthome.integration.entity.redactSecrets
import com.homecore.smarthome.integration.hue.HueIntegration
import com.homecore.smarthome.integration.hue.HueLinkButtonException
import com.homecore.smarthome.integration.hue.HuePairResult
import com.homecore.smarthome.integration.hue.HuePairing
import com.homecore.smarthome.integration.http.EspHomeIntegration
import com.homecore.smarthome.integration.http.ShellyIntegration
import com.homecore.smarthome.integration.http.TasmotaHttpIntegration
import com.homecore.smarthome.integration.mqtt.MqttIntegration
import com.homecore.smarthome.model.AutomationRule
import com.homecore.smarthome.model.CommandFailedException
import kotlinx.serialization.json.JsonObject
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
import com.homecore.smarthome.model.Protocol
import com.homecore.smarthome.model.RoomId
import com.homecore.smarthome.model.SmartDevice
import com.homecore.smarthome.model.SmartScene
import com.homecore.smarthome.model.apply
import com.homecore.smarthome.platform.localIpv4
import com.homecore.smarthome.storage.PreferencesStorage
import com.homecore.smarthome.storage.asKeyValueStore
import io.ktor.client.HttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.FlowPreview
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
 * Automations then run on the Home Assistant-compatible [AutomationSystem]: the app's rules are
 * migrated into it ([LegacyAutomationMigration], source `legacy`) next to YAML automations,
 * scripts, scenes and helpers created through the server/WebSocket API.
 */
@OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
class LocalHubRepository(
    private val scope: CoroutineScope,
    private val logger: DebugLogger,
    private val storage: PreferencesStorage,
    private val http: HttpClient,
    /** Run the hub on the entity layer (Phase 0 preview; off by default). */
    private val useEntityLayer: Boolean = false,
    /** Home location for sun triggers/conditions until one is saved (`config/core/update`); entity mode only. */
    automationLocation: HomeLocation = HomeLocation(),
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

    /**
     * Automation engine (entity mode only): runs the migrated app rules plus HA-style automations,
     * scripts, scenes and helpers. Persists in the same storage as the hub state.
     */
    val automationSystem: AutomationSystem? = entityRuntime?.let { rt ->
        AutomationSystem(
            runtime = rt,
            store = storage.asKeyValueStore(),
            defaultLocation = automationLocation,
            log = { l -> logger.log(LogChannel.SYSTEM, LogDirection.INFO, "${if (l.level == AutomationLog.Level.INFO) "" else "${l.level}: "}${l.message}", source = source) },
            notify = { title, msg ->
                val text = listOfNotNull(title, msg).joinToString(": ")
                logger.log(LogChannel.SYSTEM, LogDirection.INFO, "🔔 $text", source = source)
                notify(text)
            },
        )
    }

    override val automations: StateFlow<List<AutomationRule>> = automationSystem?.let { sys ->
        combine(state, sys.automations.instances, entityRuntime!!.states.states) { st, instances, states ->
            val legacy = st.automations.map { r ->
                val inst = instances[LegacyAutomationMigration.idOf(r.id)]
                val last = inst?.let { states[it.entityId]?.attributes?.get("last_triggered") as? kotlinx.serialization.json.JsonPrimitive }
                    ?.takeIf { it.isString }?.content?.let { runCatching { kotlinx.datetime.Instant.parse(it).toEpochMilliseconds() }.getOrNull() }
                r.copy(lastTriggeredMillis = last ?: r.lastTriggeredMillis)
            }
            val legacyIds = st.automations.map { LegacyAutomationMigration.idOf(it.id) }.toSet()
            legacy + instances.values.filter { it.id !in legacyIds && it.source != LegacyAutomationMigration.SOURCE }.map { inst ->
                val s = states[inst.entityId]
                val last = (s?.attributes?.get("last_triggered") as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it.isString }?.content
                AutomationRule(
                    id = inst.id,
                    name = inst.config?.alias ?: (s?.attributes?.get("friendly_name") as? kotlinx.serialization.json.JsonPrimitive)?.content ?: inst.id,
                    triggers = emptyList(),
                    actions = emptyList(),
                    enabled = inst.enabled,
                    lastTriggeredMillis = last?.let { runCatching { kotlinx.datetime.Instant.parse(it).toEpochMilliseconds() }.getOrNull() },
                    readOnlyReason = inst.error?.let { "Invalid configuration: $it" } ?: "YAML automation: edit it in the automation editor of the server API",
                )
            }
        }.stateIn(scope, SharingStarted.Eagerly, state.value.automations)
    } ?: state.map { it.automations }.stateIn(scope, SharingStarted.Eagerly, state.value.automations)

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
        val sys = automationSystem
        if (sys != null) {
            syncLegacyAutomations(sys, hs)
            sys.start(hs)
        } else engine.start()
        logger.log(LogChannel.SYSTEM, LogDirection.INFO, "Local hub online · ${running.value.size} integrations", source = source)
    }

    override suspend fun disconnect() = lifecycle.withLock {
        engine.stop()
        automationSystem?.stop()
        running.value.values.forEach { it.stop() }
        running.value = emptyMap()
        hubScope?.cancel(); hubScope = null
        active.value = false
    }

    /** WebSocket factory for the device services (zwave-js-server, python-matter-server). */
    private val sockets: JsonSocketFactory by lazy { KtorJsonSocketFactory(http) }

    /** The running integration with [id], if any. */
    fun runningIntegration(id: String): Integration? = running.value[id]

    /**
     * Runs an admin action of a running integration (Z-Wave inclusion, Matter commissioning...). Answers the action's result; a
     * failed action is a [CommandFailedException] with a message that carries no secrets.
     */
    suspend fun integrationAction(id: String, action: String, params: JsonObject): JsonObject {
        val integration = running.value[id] as? IntegrationActions ?: throw CommandFailedException("Integration $id has no admin actions")
        if (action !in integration.actions) throw CommandFailedException("Unknown action $action for $id")
        return integration.runAction(action, params)
    }

    private fun create(c: IntegrationConfig): Integration = when (c.kind) {
        IntegrationKind.MQTT -> MqttIntegration(c, logger)
        IntegrationKind.SHELLY -> ShellyIntegration(c, logger, http)
        IntegrationKind.TASMOTA -> TasmotaHttpIntegration(c, logger, http)
        IntegrationKind.ESPHOME -> EspHomeIntegration(c, logger, http)
        IntegrationKind.CAMERA -> CameraIntegration(c, logger, http)
        IntegrationKind.V720 -> V720Integration(c, logger)
        IntegrationKind.PV_NOVATEK -> PvIntegration(c, logger, http)
        IntegrationKind.HUE -> HueIntegration(c, logger, onFingerprint = { fp -> pinFingerprint(c.id, fp) })
        IntegrationKind.CAST -> CastIntegration(c, logger)
        IntegrationKind.SONOS -> SonosIntegration(c, logger, http.asNetHttp())
        IntegrationKind.WEATHER -> WeatherIntegration(c, logger, http.asNetHttp(), homeLocation = { automationSystem?.location?.value?.let { l -> if (l.hasCoordinates) l.latitude!! to l.longitude!! else null } })
        IntegrationKind.ZWAVE -> ZwaveIntegration(c, logger, sockets)
        IntegrationKind.MATTER -> MatterIntegration(c, logger, sockets)
        IntegrationKind.CALENDAR -> CalendarIntegration(c, logger, http.asNetHttp(), zone = { automationSystem?.location?.value?.zone ?: kotlinx.datetime.TimeZone.currentSystemDefault() })
    }

    /**
     * Stores a bridge certificate fingerprint learnt on first use (trust on first use). When the stored config already carries a
     * different fingerprint (edited meanwhile) the running integration is restarted from the stored config so the pin applies.
     */
    private fun pinFingerprint(id: String, fingerprint: String) {
        var restart = false
        mutate { s -> s.copy(integrations = s.integrations.map {
            if (it.id != id) it
            else if (it.options["fingerprint"].isNullOrBlank()) it.copy(options = it.options + ("fingerprint" to fingerprint))
            else { if (normalizeFingerprint(it.options["fingerprint"]!!) != normalizeFingerprint(fingerprint)) restart = true; it }
        }) }
        if (restart) hubScope?.launch { lifecycle.withLock { state.value.integrations.firstOrNull { it.id == id && it.enabled }?.let { c -> stopIntegration(id); hubScope?.let { startIntegration(c, it) } } } }
    }

    private fun startIntegration(c: IntegrationConfig, hs: CoroutineScope) {
        val i = create(c)
        if (i is EntityIntegration && entityRuntime != null) i.attach(entityRuntime)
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
            running.value.filter { it.value.health.value is IntegrationHealth.Failed }.forEach { (id, _) ->
                // The stored config, not the running instance's: a fingerprint pinned (or an option edited) since start applies.
                val current = state.value.integrations.firstOrNull { it.id == id }
                stopIntegration(id)
                if (current != null && current.enabled) startIntegration(current, hs)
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
        val sys = automationSystem
        if (sys != null && state.value.automations.none { it.id == ruleId }) {
            sys.automations.instance(ruleId) ?: throw CommandFailedException("Unknown automation")
            sys.automations.setEnabled(ruleId, enabled)
            return@runCatching
        }
        mutate { s -> s.copy(automations = s.automations.map { if (it.id == ruleId) it.copy(enabled = enabled) else it }) }
        sys?.automations?.setEnabled(LegacyAutomationMigration.idOf(ruleId), enabled)
    }

    override suspend fun saveAutomation(rule: AutomationRule): Result<Unit> = runCatching {
        mutate { s -> s.copy(automations = s.automations.filterNot { it.id == rule.id } + rule.copy(readOnlyReason = null)) }
    }

    override suspend fun deleteAutomation(ruleId: String): Result<Unit> = runCatching {
        val sys = automationSystem
        if (sys != null && state.value.automations.none { it.id == ruleId }) {
            sys.automations.delete(ruleId)
            return@runCatching
        }
        mutate { s -> s.copy(automations = s.automations.filterNot { it.id == ruleId }) }
    }

    override suspend fun triggerAutomation(ruleId: String): Result<Unit> = runCatching {
        val sys = automationSystem ?: return@runCatching engine.runNow(ruleId)
        val id = if (state.value.automations.any { it.id == ruleId }) LegacyAutomationMigration.idOf(ruleId) else ruleId
        if (!sys.automations.trigger(id)) throw CommandFailedException("Unknown automation")
    }

    // ------------------------------------------------------------------ automation engine (entity mode)

    /**
     * Keeps the engine in step with the app's rules and scenes: legacy scenes become `scene.*`
     * entities, legacy rules are converted (re-run when the entity registry changes so devices
     * seen later resolve) and their enabled flag is applied. Also registers
     * `homecore.device_command` / `homecore.run_scene` for commands that have no entity yet.
     */
    private fun syncLegacyAutomations(sys: AutomationSystem, hs: CoroutineScope) {
        val rt = entityRuntime ?: return
        rt.services.register("homecore", "device_command", ServiceHandler { call ->
            sendCommand(LegacyAutomationMigration.decodeCommand(call.data)).getOrThrow()
        })
        rt.services.register("homecore", "run_scene", ServiceHandler { call ->
            val id = (call.data["scene_id"] as? kotlinx.serialization.json.JsonPrimitive)?.content ?: throw IllegalArgumentException("scene_id is required")
            runScene(id).getOrThrow()
        })
        hs.launch {
            state.map { st -> st.scenes.map { it.id to it.name } }.distinctUntilChanged().collect { list ->
                sys.scenes.setExternal(LegacyAutomationMigration.SOURCE, list.map { (id, name) -> ExternalScene(id, name) { runScene(id).getOrThrow() } })
            }
        }
        hs.launch {
            combine(state.map { it.automations.map { r -> r.copy(lastTriggeredMillis = null) } }.distinctUntilChanged(), rt.registries.entities) { rules, _ -> rules }
                .debounce(100)
                .collect { rules ->
                    val migration = LegacyAutomationMigration(
                        entityOf = { deviceId, key -> rt.registries.entityByUniqueId(deviceId.substringBefore(':'), LegacyIntegrationBridge.uniqueIdOf(deviceId, key))?.entityId },
                        deviceOf = { id -> devices.value.firstOrNull { it.id == id } },
                        sceneEntityOf = { id -> sys.scenes.entityIdOf(id) },
                    )
                    // The enabled state goes in with the configs, so a disabled rule never attaches its triggers.
                    sys.automations.setExternal(
                        LegacyAutomationMigration.SOURCE,
                        rules.map(migration::convert),
                        rules.associate { LegacyAutomationMigration.idOf(it.id) to it.enabled },
                    )
                }
        }
    }

    override fun discover(): Flow<DiscoveredDevice> {
        val configured = state.value.integrations.map { it.host }.toSet()
        val subnets = (listOfNotNull(localIpv4()) + configured).mapNotNull { LanScanner.subnetOf(it) }.toSet()
            .ifEmpty { setOf("192.168.1", "192.168.0") }
        logger.log(LogChannel.SYSTEM, LogDirection.OUT, "LAN scan ${subnets.joinToString { "$it.0/24" }}", source = source)
        val lan = LanScanner(http).scan(subnets).let { f ->
            f.onEach { logger.log(LogChannel.SYSTEM, LogDirection.IN, "Found ${it.name} @ ${it.address.substringAfter("://")}", source = source) }
        }.let { f -> kotlinx.coroutines.flow.flow { f.collect { d -> if (LanScanner.parseAddress(d.address)?.second?.let { LanScanner.parseTarget(it).host } !in configured) emit(d) } } }
        // Hue, Cast and Sonos answer mDNS / SSDP, not the port scan.
        val native = kotlinx.coroutines.flow.flow {
            val have = state.value.integrations
            for (d in discoverNetworkDevices(cloudFallback = true)) {
                if (have.any { it.kind == d.kind && it.host.equals(d.host, ignoreCase = true) }) continue
                logger.log(LogChannel.SYSTEM, LogDirection.IN, "Found ${d.kind.label} ${d.label} @ ${d.host}", source = source)
                emit(DiscoveredDevice(
                    id = d.id, name = "${d.kind.label} · ${d.label}",
                    type = if (d.kind == IntegrationKind.HUE) com.homecore.smarthome.model.DeviceType.LIGHT else com.homecore.smarthome.model.DeviceType.SWITCH,
                    protocol = Protocol.WIFI, address = LanScanner.address(d.kind, if (d.port == d.kind.defaultPort) d.host else "${d.host}:${d.port}"), signalDbm = -45,
                ))
            }
        }
        return kotlinx.coroutines.flow.merge(lan, native)
    }

    /** Hue bridges, Cast devices and Sonos speakers on the LAN (mDNS / SSDP). */
    suspend fun discoverNetworkDevices(cloudFallback: Boolean = false): List<FoundNetworkDevice> =
        runCatchingCancellable { NativeDiscovery.discover(http.asNetHttp(), cloudFallback = cloudFallback) }.getOrDefault(emptyList())

    /**
     * Link-button pairing with a Hue bridge: waits up to [timeoutMs] for the button to be pressed. Returns the app key and the
     * certificate fingerprint pinned on the way; store them with [addIntegration] (key in `password`, fingerprint in `options`).
     */
    suspend fun pairHue(host: String, port: Int = 443, scheme: String = "https", timeoutMs: Long = 30_000, pollMs: Long = 2_000): HuePairResult {
        notify("Press the link button on the Hue bridge ($host)")
        return try {
            HuePairing.pair(host, port, scheme, timeoutMs, pollMs)
        } catch (e: HueLinkButtonException) {
            throw CommandFailedException(e.message ?: "Press the link button on the Hue bridge")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw CommandFailedException(redactSecrets(e.message ?: "Hue pairing failed"))
        }
    }

    override suspend fun pair(device: DiscoveredDevice, room: RoomId): Result<SmartDevice> = runCatchingCancellable {
        val (kind, target) = LanScanner.parseAddress(device.address) ?: throw CommandFailedException("Unsupported device")
        // Cameras found by ONVIF WS-Discovery may live on a non-80 port / non-standard path: `camera://ip:port/path`.
        val t = LanScanner.parseTarget(target)
        val host = t.host
        val entityKind = kind == IntegrationKind.HUE || kind == IntegrationKind.CAST || kind == IntegrationKind.SONOS
        val name = device.name.substringAfter("· ").ifBlank { kind.label }
        val cfg = when (kind) {
            IntegrationKind.HUE -> {
                val paired = pairHue(host, t.port ?: kind.defaultPort)
                addIntegration(IntegrationConfig(
                    id = "", kind = kind, name = name, host = host, port = t.port ?: kind.defaultPort, password = paired.appKey,
                    options = listOfNotNull(paired.fingerprint?.let { "fingerprint" to it }, "bridge_id" to paired.bridgeId).toMap(),
                ))
            }
            else -> addIntegration(IntegrationConfig(
                id = "", kind = kind, name = name, host = host,
                port = t.port ?: kind.defaultPort, onvifPath = t.path ?: DEFAULT_ONVIF_PATH,
            ))
        }
        if (entityKind) {
            // These integrations publish entities (lights show up as devices, players do not): wait for the first answer.
            val outcome = withTimeoutOrNull(15_000) {
                running.flatMapLatest { m -> m[cfg.id]?.health ?: flowOf(IntegrationHealth.Connecting) }.first { it is IntegrationHealth.Online || it is IntegrationHealth.Failed }
            } ?: throw CommandFailedException("${kind.label} @ $host added, but it did not answer yet")
            if (outcome is IntegrationHealth.Failed) throw CommandFailedException("${kind.label} @ $host: ${outcome.message}")
            val own = rawDevices.value.filter { it.id.startsWith(cfg.id + ":") }
            if (room != RoomId.ALL && own.isNotEmpty()) mutate { s -> s.copy(overrides = s.overrides + own.associate { it.id to (s.overrides[it.id] ?: DeviceOverride()).copy(room = room) }) }
            return@runCatchingCancellable (own.firstOrNull() ?: SmartDevice(
                id = "${cfg.id}:player", name = cfg.name, nameAr = cfg.name, room = room, type = com.homecore.smarthome.model.DeviceType.SWITCH,
                protocol = Protocol.LAN, ipAddress = host,
            )).copy(room = room)
        }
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
