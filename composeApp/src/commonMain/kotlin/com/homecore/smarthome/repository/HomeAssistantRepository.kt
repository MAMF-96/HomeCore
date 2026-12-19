package com.homecore.smarthome.repository

import com.homecore.smarthome.debug.DebugLogger
import com.homecore.smarthome.debug.LogChannel
import com.homecore.smarthome.debug.LogDirection
import com.homecore.smarthome.model.AcMode
import com.homecore.smarthome.model.AutomationAction
import com.homecore.smarthome.model.AutomationCondition
import com.homecore.smarthome.model.AutomationRule
import com.homecore.smarthome.model.AutomationTrigger
import com.homecore.smarthome.model.CommandFailedException
import com.homecore.smarthome.model.ConnectionState
import com.homecore.smarthome.model.DeviceCommand
import com.homecore.smarthome.model.DeviceType
import com.homecore.smarthome.model.DiscoveredDevice
import com.homecore.smarthome.model.HubConfig
import com.homecore.smarthome.model.Metric
import com.homecore.smarthome.model.Protocol
import com.homecore.smarthome.model.RepositorySource
import com.homecore.smarthome.model.RoomId
import com.homecore.smarthome.model.SmartDevice
import com.homecore.smarthome.model.SmartScene
import com.homecore.smarthome.model.apply
import com.homecore.smarthome.platform.currentTimeMillis
import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import kotlinx.datetime.Instant
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * Home Assistant backend over its official WebSocket API (`/api/websocket`) + REST config API.
 * Authenticate with a Long-Lived Access Token (HA profile → Security) stored as the hub API token.
 *
 *  - get_states + subscribe_events(state_changed)   → live devices / scenes / automations
 *  - config/{area,device,entity}_registry/list      → rooms (HA areas)
 *  - call_service                                    → light / switch / climate / scene / script / automation
 *  - /api/config/automation/config/{id} (REST)       → create / edit / delete automations
 *  - config_entries/flow/progress                    → integrations HA discovered on the network
 *
 * Supported entity domains: light, switch, climate, sensor (temperature/humidity/battery/power),
 * scene, script, automation. Other domains are ignored.
 */
class HomeAssistantRepository(
    private val scope: CoroutineScope,
    private val logger: DebugLogger,
    private val hubConfig: () -> HubConfig,
    private val client: HttpClient,
) : SmartHomeRepository {

    override val source = RepositorySource.LIVE
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = false }

    private val _devices = MutableStateFlow<List<SmartDevice>>(emptyList())
    override val devices: StateFlow<List<SmartDevice>> = _devices.asStateFlow()
    private val _scenes = MutableStateFlow<List<SmartScene>>(emptyList())
    override val scenes: StateFlow<List<SmartScene>> = _scenes.asStateFlow()
    private val _automations = MutableStateFlow<List<AutomationRule>>(emptyList())
    override val automations: StateFlow<List<AutomationRule>> = _automations.asStateFlow()
    private val _connection = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    override val connectionState: StateFlow<ConnectionState> = _connection.asStateFlow()

    // --- HA state mirrors -------------------------------------------------------------------
    private val states = mutableMapOf<String, JsonObject>()
    private val areaNames = mutableMapOf<String, String>()
    private val entityArea = mutableMapOf<String, String>()
    private val entityDevice = mutableMapOf<String, String>()
    private val deviceArea = mutableMapOf<String, String>()
    /** SmartDevice.id → metric → (entity_id, attribute or null for the state value). */
    private val metricSources = mutableMapOf<String, Map<Metric, Pair<String, String?>>>()
    /** automation entity_id → HA config id (needed for REST config endpoints). */
    private val automationConfigIds = mutableMapOf<String, String>()
    private val automationConfigs = mutableMapOf<String, AutomationRule>()

    // --- WebSocket plumbing -----------------------------------------------------------------
    /** All HA mirror maps are only touched on this single-threaded view of Default. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val confined = Dispatchers.Default.limitedParallelism(1)
    private var sessionJob: Job? = null
    private var requestChannel: Channel<String>? = null
    private val pending = mutableMapOf<Int, CompletableDeferred<JsonElement>>()
    private val lock = Mutex()
    private var nextId = 1

    override suspend fun connect() {
        sessionJob?.cancel()
        _connection.value = ConnectionState.Connecting
        sessionJob = scope.launch(confined) { sessionLoop() }
        // Wait briefly so callers see Connected/Error instead of Connecting where possible.
        withTimeoutOrNull(8_000) { connectionState.first { it is ConnectionState.Connected || it is ConnectionState.Error } }
    }

    override suspend fun disconnect() {
        sessionJob?.cancel()
        sessionJob = null
        requestChannel = null
        failPending("Disconnected")
        _connection.value = ConnectionState.Disconnected
    }

    private suspend fun sessionLoop() {
        var backoff = 1_000L
        while (scope.isActive) {
            val cfg = hubConfig()
            try {
                if (cfg.apiToken.isBlank()) throw CommandFailedException("Home Assistant needs a Long-Lived Access Token")
                logger.log(LogChannel.WS, LogDirection.OUT, "Connecting ${cfg.haWebSocketUrl}", source = source)
                client.webSocket(urlString = cfg.haWebSocketUrl) {
                    val out = Channel<String>(Channel.UNLIMITED)
                    requestChannel = out
                    val sender = launch { for (msg in out) send(Frame.Text(msg)) }
                    try {
                        for (frame in incoming) {
                            if (frame !is Frame.Text) continue
                            val text = frame.readText()
                            val msg = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull() ?: continue
                            when (msg.str("type")) {
                                "auth_required" -> send(Frame.Text(buildJsonObject {
                                    put("type", "auth"); put("access_token", cfg.apiToken)
                                }.toString()))
                                "auth_ok" -> {
                                    logger.log(LogChannel.WS, LogDirection.IN, "auth_ok · HA ${msg.str("ha_version")}", source = source)
                                    backoff = 1_000L
                                    launch(confined) { initialSync() }
                                }
                                "auth_invalid" -> throw CommandFailedException("Home Assistant rejected the token: ${msg.str("message")}")
                                "result", "pong" -> {
                                    val id = msg["id"]?.jsonPrimitive?.intOrNull ?: continue
                                    val d = lock.withLock { pending.remove(id) } ?: continue
                                    if (msg.str("type") == "pong" || msg["success"]?.jsonPrimitive?.booleanOrNull == true) d.complete(msg["result"] ?: JsonNull)
                                    else d.completeExceptionally(CommandFailedException(msg["error"]?.jsonObject?.str("message") ?: "HA error"))
                                }
                                "event" -> handleEvent(msg["event"]?.jsonObject)
                            }
                        }
                    } finally {
                        sender.cancel()
                        requestChannel = null
                    }
                }
                throw CommandFailedException("Connection closed")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failPending(e.message ?: "closed")
                _connection.value = ConnectionState.Error(e.message ?: "Home Assistant unreachable")
                logger.log(LogChannel.WS, LogDirection.ERROR, "HA: ${e.message}; retry in ${backoff}ms", source = source)
            }
            delay(backoff)
            backoff = (backoff * 2).coerceAtMost(30_000L)
        }
    }

    private suspend fun failPending(reason: String) = lock.withLock {
        pending.values.forEach { it.completeExceptionally(CommandFailedException(reason)) }
        pending.clear()
    }

    private suspend fun request(type: String, body: JsonObjectBuilder.() -> Unit = {}): JsonElement {
        val out = requestChannel ?: throw CommandFailedException("Not connected to Home Assistant")
        val deferred = CompletableDeferred<JsonElement>()
        val payload = lock.withLock {
            val id = nextId++
            pending[id] = deferred
            buildJsonObject { put("id", id); put("type", type); body() }
        }
        if (type == "call_service") logger.log(LogChannel.WS, LogDirection.OUT, "call_service", payload.toString(), source)
        out.send(payload.toString())
        return withTimeout(10_000) { deferred.await() }
    }

    private suspend fun initialSync() {
        try {
            val start = currentTimeMillis()
            runCatching {
                request("config/area_registry/list").jsonArray.forEach { a ->
                    a.jsonObject.str("area_id")?.let { id -> areaNames[id] = a.jsonObject.str("name") ?: id }
                }
                request("config/device_registry/list").jsonArray.forEach { d ->
                    val o = d.jsonObject
                    val id = o.str("id") ?: return@forEach
                    o.str("area_id")?.let { deviceArea[id] = it }
                }
                request("config/entity_registry/list").jsonArray.forEach { e ->
                    val o = e.jsonObject
                    val id = o.str("entity_id") ?: return@forEach
                    o.str("area_id")?.let { entityArea[id] = it }
                    o.str("device_id")?.let { entityDevice[id] = it }
                }
            }.onFailure { logger.log(LogChannel.WS, LogDirection.ERROR, "Registry read failed (needs admin token): ${it.message}", source = source) }

            states.clear()
            request("get_states").jsonArray.forEach { s ->
                val o = s.jsonObject
                o.str("entity_id")?.let { states[it] = o }
            }
            request("subscribe_events") { put("event_type", "state_changed") }
            rebuild()
            loadAutomationConfigs()
            _connection.value = ConnectionState.Connected(source)
            logger.log(LogChannel.WS, LogDirection.IN, "Synced ${states.size} entities → ${_devices.value.size} devices", source = source, latencyMs = currentTimeMillis() - start)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _connection.value = ConnectionState.Error(e.message ?: "Sync failed")
        }
    }

    private fun handleEvent(event: JsonObject?) {
        val data = event?.get("data")?.jsonObject ?: return
        val entityId = data.str("entity_id") ?: return
        val newState = data["new_state"]
        if (newState == null || newState is JsonNull) states.remove(entityId) else states[entityId] = newState.jsonObject
        if (entityId.substringBefore('.') in DOMAINS) {
            logger.log(LogChannel.WS, LogDirection.IN, "state_changed $entityId → ${(newState as? JsonObject)?.str("state")}", source = source)
            rebuild()
        }
    }

    // --- Entity → model mapping -------------------------------------------------------------

    private fun rebuild() {
        val devices = mutableListOf<SmartDevice>()
        val metrics = mutableMapOf<String, Map<Metric, Pair<String, String?>>>()
        val byDevice = states.keys.groupBy { entityDevice[it] }

        fun sibling(entityId: String, deviceClass: String): String? =
            entityDevice[entityId]?.let { dev -> byDevice[dev]?.firstOrNull { it.startsWith("sensor.") && states[it]?.attr("device_class") == deviceClass } }

        for ((id, st) in states) {
            val domain = id.substringBefore('.')
            val name = st.attr("friendly_name") ?: id
            val online = st.str("state") !in setOf("unavailable", "unknown")
            val area = areaOf(id)
            val base = SmartDevice(
                id = id, name = name, nameAr = name, room = roomFor(area), type = DeviceType.SWITCH,
                isOnline = online, protocol = Protocol.LAN, ipAddress = id, areaName = area,
            )
            when (domain) {
                "light" -> {
                    val rgb = st.attrObj("rgb_color")?.let { it as? JsonArray }?.mapNotNull { it.jsonPrimitive.intOrNull }
                    devices += base.copy(
                        type = DeviceType.LIGHT, isOn = st.str("state") == "on",
                        brightness = st.attrNum("brightness")?.let { (it / 255.0 * 100).toInt() } ?: if (st.str("state") == "on") 100 else 0,
                        colorTempKelvin = st.attrNum("color_temp_kelvin")?.toInt() ?: 4000,
                        rgbHex = rgb?.takeIf { it.size == 3 }?.let { "#" + it.joinToString("") { c -> c.toString(16).padStart(2, '0').uppercase() } } ?: "#FFFFFF",
                    )
                    metrics[id] = mapOf(Metric.BRIGHTNESS to (id to "brightness"))
                }
                "switch" -> {
                    val powerEntity = sibling(id, "power")
                    devices += base.copy(
                        type = DeviceType.SWITCH, isOn = st.str("state") == "on",
                        powerWatts = powerEntity?.let { states[it]?.str("state")?.toDoubleOrNull() } ?: if (st.str("state") == "on") null else 0.0,
                    )
                    powerEntity?.let { metrics[id] = mapOf(Metric.POWER to (it to null)) }
                }
                "climate" -> {
                    val mode = st.str("state")
                    devices += base.copy(
                        type = DeviceType.AC, isOn = mode != "off" && online,
                        targetTempC = st.attrNum("temperature")?.let { kotlin.math.round(it).toInt() } ?: 24,
                        ambientTempC = st.attrNum("current_temperature"),
                        acMode = when (mode) { "cool" -> AcMode.COOL; "heat" -> AcMode.HEAT; "fan_only" -> AcMode.FAN; else -> AcMode.AUTO },
                    )
                    metrics[id] = mapOf(Metric.TEMPERATURE to (id to "current_temperature"), Metric.TARGET_TEMP to (id to "temperature"))
                }
                "sensor" -> {
                    val cls = st.attr("device_class")
                    // One SENSOR card per physical device: anchor on the temperature entity (or humidity if alone).
                    val anchor = cls == "temperature" || (cls == "humidity" && sibling(id, "temperature") == null)
                    if (anchor) {
                        val tempId = if (cls == "temperature") id else null
                        val humId = if (cls == "humidity") id else sibling(id, "humidity")
                        val battId = sibling(id, "battery")
                        devices += base.copy(
                            type = DeviceType.SENSOR,
                            name = deviceFriendly(id, name), nameAr = deviceFriendly(id, name),
                            temperatureC = tempId?.let { states[it]?.str("state")?.toDoubleOrNull() },
                            humidityPercent = humId?.let { states[it]?.str("state")?.toDoubleOrNull()?.toInt() },
                            batteryPercent = battId?.let { states[it]?.str("state")?.toDoubleOrNull()?.toInt() },
                        )
                        metrics[id] = buildMap {
                            tempId?.let { put(Metric.TEMPERATURE, it to null) }
                            humId?.let { put(Metric.HUMIDITY, it to null) }
                        }
                    }
                }
            }
        }
        metricSources.clear(); metricSources.putAll(metrics)
        _devices.value = devices.sortedWith(compareBy({ it.room.ordinal }, { it.type.ordinal }, { it.name }))

        _scenes.value = states.filterKeys { it.startsWith("scene.") || it.startsWith("script.") }.map { (id, st) ->
            val name = st.attr("friendly_name") ?: id
            val lower = name.lowercase()
            SmartScene(
                id = id, name = name, nameAr = name,
                icon = when {
                    "morning" in lower || "wake" in lower -> "sunny"
                    "movie" in lower || "tv" in lower || "cinema" in lower -> "movie"
                    "away" in lower || "leave" in lower -> "away"
                    else -> if (id.startsWith("script.")) "script" else "night"
                },
                commands = emptyList(),
            )
        }.sortedBy { it.name }

        _automations.value = states.filterKeys { it.startsWith("automation.") }.map { (id, st) ->
            st.attr("id")?.let { automationConfigIds[id] = it }
            val parsed = automationConfigs[id]
            (parsed ?: AutomationRule(id, st.attr("friendly_name") ?: id, emptyList(), emptyList(), emptyList(),
                readOnlyReason = "Loading definition from Home Assistant…")).copy(
                id = id,
                name = st.attr("friendly_name") ?: parsed?.name ?: id,
                enabled = st.str("state") == "on",
                lastTriggeredMillis = st.attr("last_triggered")?.let { runCatching { Instant.parse(it).toEpochMilliseconds() }.getOrNull() },
            )
        }.sortedBy { it.name }
    }

    private fun deviceFriendly(entityId: String, fallback: String) =
        fallback.removeSuffix(" Temperature").removeSuffix(" temperature").removeSuffix(" Humidity").removeSuffix(" humidity").ifBlank { entityId }

    private fun areaOf(entityId: String): String? {
        val areaId = entityArea[entityId] ?: entityDevice[entityId]?.let { deviceArea[it] } ?: return null
        return areaNames[areaId] ?: areaId
    }

    private fun roomFor(area: String?): RoomId {
        val a = area?.lowercase() ?: return RoomId.OTHER
        return when {
            listOf("living", "lounge", "family", "salon", "صالة", "صالون").any { it in a } -> RoomId.LIVING_ROOM
            listOf("bed", "master", "نوم").any { it in a } -> RoomId.BEDROOM
            listOf("kitchen", "مطبخ").any { it in a } -> RoomId.KITCHEN
            else -> RoomId.OTHER
        }
    }

    // --- Commands ---------------------------------------------------------------------------

    override suspend fun refresh(): Result<Unit> = call("refresh") { withContext(confined) { refreshLocked() } }

    private suspend fun refreshLocked() {
        states.clear()
        request("get_states").jsonArray.forEach { s -> s.jsonObject.str("entity_id")?.let { states[it] = s.jsonObject } }
        rebuild()
        loadAutomationConfigs()
    }

    override suspend fun sendCommand(command: DeviceCommand): Result<SmartDevice> = call("command ${command.deviceId}") {
        val device = _devices.value.firstOrNull { it.id == command.deviceId } ?: throw CommandFailedException("Unknown entity ${command.deviceId}")
        if (!device.isControllable) throw CommandFailedException("${device.name} is read-only")
        serviceCallsFor(device, command).forEach { (service, data) -> callService(service, device.id, data) }
        device.apply(command) // optimistic; the authoritative state arrives via state_changed
    }

    private fun serviceCallsFor(d: SmartDevice, c: DeviceCommand): List<Pair<String, JsonObject>> = when (d.type) {
        DeviceType.LIGHT ->
            if (c.isOn == false) listOf("light.turn_off" to JsonObject(emptyMap()))
            else listOf("light.turn_on" to buildJsonObject {
                c.brightness?.let { put("brightness_pct", it) }
                c.colorTempKelvin?.let { put("color_temp_kelvin", it) }
                c.rgbHex?.removePrefix("#")?.takeIf { it.length == 6 }?.let { hex ->
                    putJsonArray("rgb_color") { (0..2).forEach { i -> add(hex.substring(i * 2, i * 2 + 2).toInt(16)) } }
                }
            })
        DeviceType.SWITCH -> listOfNotNull(c.isOn?.let { (if (it) "switch.turn_on" else "switch.turn_off") to JsonObject(emptyMap()) })
        DeviceType.AC -> buildList {
            if (c.isOn == false) { add("climate.turn_off" to JsonObject(emptyMap())); return@buildList }
            c.acMode?.let { m -> add("climate.set_hvac_mode" to buildJsonObject { put("hvac_mode", hvac(m)) }) }
            c.targetTempC?.let { t -> add("climate.set_temperature" to buildJsonObject { put("temperature", t) }) }
            if (c.isOn == true && c.acMode == null && !d.isOn) add("climate.turn_on" to JsonObject(emptyMap()))
        }
        DeviceType.SENSOR, DeviceType.CAMERA -> emptyList()
    }

    private fun hvac(m: AcMode) = when (m) { AcMode.COOL -> "cool"; AcMode.HEAT -> "heat"; AcMode.FAN -> "fan_only"; AcMode.AUTO -> "auto" }

    private suspend fun callService(service: String, entityId: String, data: JsonObject = JsonObject(emptyMap())) {
        request("call_service") {
            put("domain", service.substringBefore('.'))
            put("service", service.substringAfter('.'))
            if (data.isNotEmpty()) put("service_data", data)
            putJsonObject("target") { put("entity_id", entityId) }
        }
    }

    override suspend fun runScene(sceneId: String): Result<Unit> = call("scene $sceneId") {
        callService(if (sceneId.startsWith("script.")) "script.turn_on" else "scene.turn_on", sceneId)
    }

    override suspend fun setAutomationEnabled(ruleId: String, enabled: Boolean): Result<Unit> = call("automation $ruleId") {
        callService(if (enabled) "automation.turn_on" else "automation.turn_off", ruleId)
    }

    override suspend fun triggerAutomation(ruleId: String): Result<Unit> = call("trigger $ruleId") {
        callService("automation.trigger", ruleId, buildJsonObject { put("skip_condition", true) })
    }

    override suspend fun saveAutomation(rule: AutomationRule): Result<Unit> = call("save automation") { withContext(confined) {
        val configId = automationConfigIds[rule.id] ?: rule.id.removePrefix("automation.").ifBlank { "homecore_${currentTimeMillis()}" }
        val body = toHaConfig(rule, configId)
        logger.log(LogChannel.HTTP, LogDirection.OUT, "POST /api/config/automation/config/$configId", body.toString(), source)
        val r = client.post("${hubConfig().baseUrl}/api/config/automation/config/$configId") {
            contentType(ContentType.Application.Json); setBody(body.toString())
        }
        if (!r.status.isSuccess()) throw CommandFailedException("HA ${r.status.value}: ${r.bodyAsText().take(160)}")
        delay(600) // HA reloads automations asynchronously
        refreshLocked()
    } }

    override suspend fun deleteAutomation(ruleId: String): Result<Unit> = call("delete automation") {
        val configId = automationConfigIds[ruleId] ?: throw CommandFailedException("Automation not editable (no config id — is it defined in YAML?)")
        val r = client.delete("${hubConfig().baseUrl}/api/config/automation/config/$configId")
        if (!r.status.isSuccess()) throw CommandFailedException("HA ${r.status.value}")
        automationConfigs.remove(ruleId)
    }

    override fun discover(): Flow<DiscoveredDevice> = flow {
        logger.log(LogChannel.WS, LogDirection.OUT, "config_entries/flow/progress", source = source)
        val flows = request("config_entries/flow/progress").jsonArray
        logger.log(LogChannel.WS, LogDirection.IN, "HA discovered ${flows.size} integration(s)", source = source)
        flows.forEach { f ->
            val o = f.jsonObject
            val handler = o.str("handler") ?: "integration"
            val title = o["context"]?.jsonObject?.get("title_placeholders")?.jsonObject?.str("name")
            emit(DiscoveredDevice(o.str("flow_id") ?: handler, title ?: handler, DeviceType.SWITCH, Protocol.LAN, "HA · $handler", 0))
        }
    }

    override suspend fun pair(device: DiscoveredDevice, room: RoomId): Result<SmartDevice> =
        Result.failure(CommandFailedException("Finish “${device.name}” in Home Assistant → Settings → Devices & services, then it appears here automatically."))

    override suspend fun ping(): Result<Long> = call("ping") {
        val start = currentTimeMillis()
        request("ping")
        currentTimeMillis() - start
    }

    // --- Automation config translation (HA 2024.10+ schema: triggers / conditions / actions) ---

    private suspend fun loadAutomationConfigs() {
        for ((entityId, configId) in automationConfigIds.toMap()) {
            runCatching {
                val r = client.get("${hubConfig().baseUrl}/api/config/automation/config/$configId")
                if (r.status.isSuccess()) automationConfigs[entityId] = fromHaConfig(entityId, json.parseToJsonElement(r.bodyAsText()).jsonObject)
            }
        }
        rebuild()
    }

    private fun entityFor(deviceId: String, metric: Metric?): Pair<String, String?> =
        metric?.let { metricSources[deviceId]?.get(it) } ?: (deviceId to null)

    private fun deviceForEntity(entityId: String, attribute: String?): Pair<String, Metric?>? {
        metricSources.forEach { (dev, m) -> m.forEach { (metric, src) -> if (src.first == entityId && src.second == attribute) return dev to metric } }
        return if (attribute == null) entityId to null else null
    }

    fun toHaConfig(rule: AutomationRule, configId: String): JsonObject = buildJsonObject {
        put("id", configId); put("alias", rule.name); put("description", "Managed by HomeCore"); put("mode", "single")
        putJsonArray("triggers") {
            rule.triggers.forEach { t ->
                addJsonObject {
                    when (t) {
                        is AutomationTrigger.Time -> { put("trigger", "time"); put("at", "${t.at}:00") }
                        is AutomationTrigger.State -> { put("trigger", "state"); put("entity_id", t.deviceId); put("to", if (t.on) "on" else "off") }
                        is AutomationTrigger.NumericState -> numeric(this, "trigger", t.deviceId, t.metric, t.above, t.below)
                    }
                }
            }
        }
        putJsonArray("conditions") {
            rule.conditions.forEach { c ->
                addJsonObject {
                    when (c) {
                        is AutomationCondition.State -> { put("condition", "state"); put("entity_id", c.deviceId); put("state", if (c.on) "on" else "off") }
                        is AutomationCondition.NumericState -> numeric(this, "condition", c.deviceId, c.metric, c.above, c.below)
                        is AutomationCondition.TimeWindow -> { put("condition", "time"); put("after", "${c.after}:00"); put("before", "${c.before}:00") }
                    }
                }
            }
        }
        putJsonArray("actions") {
            rule.actions.forEach { a ->
                when (a) {
                    is AutomationAction.Device -> {
                        val d = _devices.value.firstOrNull { it.id == a.command.deviceId }
                        val calls = d?.let { serviceCallsFor(it, a.command) } ?: emptyList()
                        calls.forEach { (service, data) ->
                            addJsonObject {
                                put("action", service)
                                putJsonObject("target") { put("entity_id", a.command.deviceId) }
                                if (data.isNotEmpty()) put("data", data)
                            }
                        }
                    }
                    is AutomationAction.Scene -> addJsonObject {
                        put("action", if (a.sceneId.startsWith("script.")) "script.turn_on" else "scene.turn_on")
                        putJsonObject("target") { put("entity_id", a.sceneId) }
                    }
                    is AutomationAction.Delay -> addJsonObject { putJsonObject("delay") { put("seconds", a.seconds) } }
                    is AutomationAction.Notify -> addJsonObject {
                        put("action", "persistent_notification.create")
                        putJsonObject("data") { put("title", rule.name); put("message", a.message) }
                    }
                }
            }
        }
    }

    private fun numeric(b: JsonObjectBuilder, key: String, deviceId: String, metric: Metric, above: Double?, below: Double?) {
        val (entity, attr) = entityFor(deviceId, metric)
        val scale = if (metric == Metric.BRIGHTNESS) 2.55 else 1.0
        b.put(key, "numeric_state"); b.put("entity_id", entity)
        attr?.let { b.put("attribute", it) }
        above?.let { b.put("above", it * scale) }
        below?.let { b.put("below", it * scale) }
    }

    fun fromHaConfig(entityId: String, cfg: JsonObject): AutomationRule {
        val unsupported = mutableListOf<String>()
        fun list(vararg keys: String): List<JsonObject> = keys.firstNotNullOfOrNull { k -> cfg[k] }
            ?.let { if (it is JsonArray) it.map { e -> e.jsonObject } else listOf(it.jsonObject) } ?: emptyList()
        fun entityOf(o: JsonObject) = o["entity_id"]?.let { if (it is JsonArray) it.firstOrNull()?.jsonPrimitive?.contentOrNull else it.jsonPrimitive.contentOrNull }

        val triggers = list("triggers", "trigger").mapNotNull { t ->
            when (t.str("trigger") ?: t.str("platform")) {
                "time" -> t.str("at")?.take(5)?.let { AutomationTrigger.Time(it) }
                "state" -> entityOf(t)?.let { e -> t.str("to")?.takeIf { it == "on" || it == "off" }?.let { AutomationTrigger.State(e, it == "on") } }
                "numeric_state" -> entityOf(t)?.let { e ->
                    deviceForEntity(e, t.str("attribute"))?.let { (dev, m) ->
                        AutomationTrigger.NumericState(dev, m ?: Metric.TEMPERATURE, t.num("above"), t.num("below"))
                    }
                }
                else -> null
            } ?: run { unsupported += "trigger ${t.str("trigger") ?: t.str("platform")}"; null }
        }
        val conditions = list("conditions", "condition").mapNotNull { c ->
            when (c.str("condition")) {
                "state" -> entityOf(c)?.let { e -> c.str("state")?.takeIf { it == "on" || it == "off" }?.let { AutomationCondition.State(e, it == "on") } }
                "numeric_state" -> entityOf(c)?.let { e ->
                    deviceForEntity(e, c.str("attribute"))?.let { (dev, m) -> AutomationCondition.NumericState(dev, m ?: Metric.TEMPERATURE, c.num("above"), c.num("below")) }
                }
                "time" -> {
                    val a = c.str("after")?.take(5); val b = c.str("before")?.take(5)
                    if (a != null && b != null) AutomationCondition.TimeWindow(a, b) else null
                }
                else -> null
            } ?: run { unsupported += "condition ${c.str("condition")}"; null }
        }
        val actions = list("actions", "action").mapNotNull { a ->
            val service = a.str("action") ?: a.str("service")
            val target = a["target"]?.jsonObject?.let(::entityOf) ?: entityOf(a)
            val data = a["data"]?.jsonObject ?: JsonObject(emptyMap())
            when {
                a["delay"] != null -> a["delay"]?.let { d ->
                    if (d is JsonObject) AutomationAction.Delay(((d.num("hours") ?: 0.0) * 3600 + (d.num("minutes") ?: 0.0) * 60 + (d.num("seconds") ?: 0.0)).toInt())
                    else d.jsonPrimitive.contentOrNull?.split(':')?.takeIf { it.size == 3 }?.let { p ->
                        AutomationAction.Delay(p[0].toInt() * 3600 + p[1].toInt() * 60 + p[2].toDouble().toInt())
                    }
                }
                service == "scene.turn_on" || service == "script.turn_on" -> target?.let { AutomationAction.Scene(it) }
                service?.startsWith("notify.") == true || service == "persistent_notification.create" ->
                    AutomationAction.Notify(data.str("message") ?: "")
                service != null && target != null -> deviceCommandFor(service, target, data)?.let { AutomationAction.Device(it) }
                else -> null
            } ?: run { unsupported += "action ${service ?: a.keys.firstOrNull()}"; null }
        }
        return AutomationRule(
            id = entityId, name = cfg.str("alias") ?: entityId, triggers = triggers, conditions = conditions, actions = actions,
            readOnlyReason = unsupported.takeIf { it.isNotEmpty() }?.let { "Edit in Home Assistant (uses ${it.distinct().joinToString()})" },
        )
    }

    private fun deviceCommandFor(service: String, entityId: String, data: JsonObject): DeviceCommand? = when (service) {
        "light.turn_on" -> DeviceCommand(entityId, isOn = true,
            brightness = data.num("brightness_pct")?.toInt() ?: data.num("brightness")?.let { (it / 2.55).toInt() },
            colorTempKelvin = data.num("color_temp_kelvin")?.toInt())
        "light.turn_off", "switch.turn_off", "climate.turn_off" -> DeviceCommand(entityId, isOn = false)
        "switch.turn_on", "climate.turn_on" -> DeviceCommand(entityId, isOn = true)
        "climate.set_temperature" -> DeviceCommand(entityId, isOn = true, targetTempC = data.num("temperature")?.toInt())
        "climate.set_hvac_mode" -> when (data.str("hvac_mode")) {
            "off" -> DeviceCommand(entityId, isOn = false)
            "cool" -> DeviceCommand(entityId, isOn = true, acMode = AcMode.COOL)
            "heat" -> DeviceCommand(entityId, isOn = true, acMode = AcMode.HEAT)
            "fan_only" -> DeviceCommand(entityId, isOn = true, acMode = AcMode.FAN)
            else -> DeviceCommand(entityId, isOn = true, acMode = AcMode.AUTO)
        }
        else -> null
    }

    private suspend fun <T> call(label: String, block: suspend () -> T): Result<T> = try {
        Result.success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        logger.log(LogChannel.WS, LogDirection.ERROR, "$label failed: ${e.message}", source = source)
        Result.failure(if (e is CommandFailedException) e else CommandFailedException(e.message ?: "Home Assistant error"))
    }

    private companion object {
        val DOMAINS = setOf("light", "switch", "climate", "sensor", "scene", "script", "automation")
    }
}

private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
private fun JsonObject.num(key: String): Double? = (this[key] as? JsonPrimitive)?.let { it.doubleOrNull ?: it.contentOrNull?.toDoubleOrNull() }
private fun JsonObject.attrObj(key: String): JsonElement? = this["attributes"]?.jsonObject?.get(key)
private fun JsonObject.attr(key: String): String? = (attrObj(key) as? JsonPrimitive)?.contentOrNull
private fun JsonObject.attrNum(key: String): Double? = (attrObj(key) as? JsonPrimitive)?.doubleOrNull
