package com.homecore.smarthome.repository

import com.homecore.smarthome.debug.DebugLogger
import com.homecore.smarthome.debug.LogChannel
import com.homecore.smarthome.debug.LogDirection
import com.homecore.smarthome.model.AutomationRule
import com.homecore.smarthome.model.CommandFailedException
import com.homecore.smarthome.model.ConnectionState
import com.homecore.smarthome.model.DeviceCommand
import com.homecore.smarthome.model.DiscoveredDevice
import com.homecore.smarthome.model.HubConfig
import com.homecore.smarthome.model.RepositorySource
import com.homecore.smarthome.model.RoomId
import com.homecore.smarthome.model.SmartDevice
import com.homecore.smarthome.model.SmartScene
import com.homecore.smarthome.platform.currentTimeMillis
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.serialization.kotlinx.json.json
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.CancellationException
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
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Talks to a HomeCore hub (or any bridge exposing the same contract):
 *
 *   GET   /api/v1/health
 *   GET   /api/v1/devices | /scenes | /automations
 *   POST  /api/v1/devices/{id}/command     body: DeviceCommand
 *   POST  /api/v1/scenes/{id}/run
 *   PATCH /api/v1/automations/{id}          body: {"enabled": bool}
 *   POST  /api/v1/automations               body: AutomationRule (upsert)
 *   DELETE /api/v1/automations/{id}  ·  POST /api/v1/automations/{id}/trigger
 *   POST  /api/v1/discovery/scan            → List<DiscoveredDevice>
 *   POST  /api/v1/devices/pair              body: PairRequest → SmartDevice
 *   WS    /ws                               pushes {"type":"device_state","device":{...}}
 *
 * The hub bridges to MQTT (topicPrefix/{id}/set, topicPrefix/{id}/state) and LAN devices, so
 * the app only needs HTTP + WebSocket, which work identically on all three platforms.
 */
class LiveSmartHomeRepository(
    private val scope: CoroutineScope,
    private val logger: DebugLogger,
    private val hubConfig: () -> HubConfig,
    private val client: HttpClient,
) : SmartHomeRepository {

    override val source = RepositorySource.LIVE

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }

    private val _devices = MutableStateFlow<List<SmartDevice>>(emptyList())
    override val devices: StateFlow<List<SmartDevice>> = _devices.asStateFlow()
    private val _scenes = MutableStateFlow<List<SmartScene>>(emptyList())
    override val scenes: StateFlow<List<SmartScene>> = _scenes.asStateFlow()
    private val _automations = MutableStateFlow<List<AutomationRule>>(emptyList())
    override val automations: StateFlow<List<AutomationRule>> = _automations.asStateFlow()
    private val _connection = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    override val connectionState: StateFlow<ConnectionState> = _connection.asStateFlow()

    private var socketJob: Job? = null

    override suspend fun connect() {
        _connection.value = ConnectionState.Connecting
        val cfg = hubConfig()
        logger.log(LogChannel.HTTP, LogDirection.OUT, "Connecting to ${cfg.baseUrl}", source = source)
        refresh()
            .onSuccess {
                _connection.value = ConnectionState.Connected(source)
                startSocket()
            }
            .onFailure {
                _connection.value = ConnectionState.Error(it.message ?: "Hub unreachable")
                // Keep retrying in background so the app recovers when the hub comes back.
                startSocket()
            }
    }

    override suspend fun disconnect() {
        socketJob?.cancel()
        socketJob = null
        _connection.value = ConnectionState.Disconnected
    }

    override suspend fun refresh(): Result<Unit> = call("GET /devices") {
        _devices.value = getJson("/api/v1/devices")
        _scenes.value = runCatching { getJson<List<SmartScene>>("/api/v1/scenes") }.getOrDefault(_scenes.value)
        _automations.value = runCatching { getJson<List<AutomationRule>>("/api/v1/automations") }.getOrDefault(_automations.value)
    }

    override suspend fun sendCommand(command: DeviceCommand): Result<SmartDevice> = call("command ${command.deviceId}") {
        val body = json.encodeToString(DeviceCommand.serializer(), command)
        logger.log(LogChannel.HTTP, LogDirection.OUT, "POST /devices/${command.deviceId}/command", body, source)
        val start = currentTimeMillis()
        val response = client.post(url("/api/v1/devices/${command.deviceId}/command")) {
            contentType(ContentType.Application.Json); setBody(body)
        }.ensureSuccess()
        val text = response.bodyAsText()
        logger.log(LogChannel.HTTP, LogDirection.IN, "${response.status.value} command ack", text, source, currentTimeMillis() - start)
        val device = json.decodeFromString(SmartDevice.serializer(), text)
        upsert(device)
        device
    }

    override suspend fun runScene(sceneId: String): Result<Unit> = call("scene $sceneId") {
        logger.log(LogChannel.HTTP, LogDirection.OUT, "POST /scenes/$sceneId/run", source = source)
        client.post(url("/api/v1/scenes/$sceneId/run")).ensureSuccess()
        refresh().getOrThrow()
    }

    override suspend fun setAutomationEnabled(ruleId: String, enabled: Boolean): Result<Unit> = call("automation $ruleId") {
        client.patch(url("/api/v1/automations/$ruleId")) {
            contentType(ContentType.Application.Json); setBody("""{"enabled":$enabled}""")
        }.ensureSuccess()
        _automations.update { list -> list.map { if (it.id == ruleId) it.copy(enabled = enabled) else it } }
    }

    override suspend fun saveAutomation(rule: AutomationRule): Result<Unit> = call("save automation") {
        client.post(url("/api/v1/automations")) {
            contentType(ContentType.Application.Json); setBody(json.encodeToString(AutomationRule.serializer(), rule))
        }.ensureSuccess()
        _automations.update { list -> if (list.any { it.id == rule.id }) list.map { if (it.id == rule.id) rule else it } else list + rule }
    }

    override suspend fun deleteAutomation(ruleId: String): Result<Unit> = call("delete automation") {
        client.delete(url("/api/v1/automations/$ruleId")).ensureSuccess()
        _automations.update { it.filterNot { r -> r.id == ruleId } }
    }

    override suspend fun triggerAutomation(ruleId: String): Result<Unit> = call("trigger automation") {
        client.post(url("/api/v1/automations/$ruleId/trigger")).ensureSuccess()
    }

    override fun discover(): Flow<DiscoveredDevice> = flow {
        logger.log(LogChannel.HTTP, LogDirection.OUT, "POST /discovery/scan", source = source)
        val found: List<DiscoveredDevice> = client.post(url("/api/v1/discovery/scan")).ensureSuccess().body()
        logger.log(LogChannel.HTTP, LogDirection.IN, "Discovery returned ${found.size} device(s)", source = source)
        found.forEach { emit(it) }
    }

    override suspend fun pair(device: DiscoveredDevice, room: RoomId): Result<SmartDevice> = call("pair ${device.id}") {
        val created: SmartDevice = client.post(url("/api/v1/devices/pair")) {
            contentType(ContentType.Application.Json); setBody(PairRequest(device, room))
        }.ensureSuccess().body()
        upsert(created)
        created
    }

    override suspend fun ping(): Result<Long> = call("ping") {
        val start = currentTimeMillis()
        client.get(url("/api/v1/health")).ensureSuccess()
        (currentTimeMillis() - start).also {
            logger.log(LogChannel.HTTP, LogDirection.IN, "Health OK", source = source, latencyMs = it)
        }
    }

    // --- internals ----------------------------------------------------------------------

    private fun startSocket() {
        socketJob?.cancel()
        socketJob = scope.launch {
            var backoff = 1_000L
            while (isActive) {
                try {
                    val cfg = hubConfig()
                    client.webSocket(urlString = cfg.wsUrl) {
                        logger.log(LogChannel.WS, LogDirection.INFO, "WebSocket open ${cfg.wsUrl}", source = source)
                        _connection.value = ConnectionState.Connected(source)
                        backoff = 1_000L
                        for (frame in incoming) {
                            if (frame is Frame.Text) handleSocketMessage(frame.readText())
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _connection.value = ConnectionState.Error(e.message ?: "WebSocket closed")
                    logger.log(LogChannel.WS, LogDirection.ERROR, "WebSocket: ${e.message}; retry in ${backoff}ms", source = source)
                }
                delay(backoff)
                backoff = (backoff * 2).coerceAtMost(30_000L)
            }
        }
    }

    private fun handleSocketMessage(text: String) {
        logger.log(LogChannel.WS, LogDirection.IN, "push", text, source)
        val obj = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull() ?: return
        when (obj["type"]?.jsonPrimitive?.content) {
            "device_state" -> obj["device"]?.let { el ->
                runCatching { json.decodeFromJsonElement(SmartDevice.serializer(), el) }.getOrNull()?.let(::upsert)
            }
            "device_removed" -> obj["id"]?.jsonPrimitive?.content?.let { id -> _devices.update { it.filterNot { d -> d.id == id } } }
        }
    }

    private fun upsert(device: SmartDevice) = _devices.update { list ->
        if (list.any { it.id == device.id }) list.map { if (it.id == device.id) device else it } else list + device
    }

    private fun url(path: String) = hubConfig().baseUrl + path

    private suspend inline fun <reified T> getJson(path: String): T {
        val start = currentTimeMillis()
        val response = client.get(url(path)).ensureSuccess()
        logger.log(LogChannel.HTTP, LogDirection.IN, "GET $path → ${response.status.value}", source = source, latencyMs = currentTimeMillis() - start)
        return response.body()
    }

    private suspend fun HttpResponse.ensureSuccess(): HttpResponse {
        if (!status.isSuccess()) throw CommandFailedException("Hub ${status.value}: ${bodyAsText().take(120)}")
        return this
    }

    private suspend fun <T> call(label: String, block: suspend () -> T): Result<T> = try {
        Result.success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        logger.log(LogChannel.HTTP, LogDirection.ERROR, "$label failed: ${e.message}", source = source)
        Result.failure(if (e is CommandFailedException) e else CommandFailedException(e.message ?: e::class.simpleName ?: "Network error"))
    }

    @Serializable
    private data class PairRequest(val device: DiscoveredDevice, val room: RoomId)

    companion object {
        fun createClient(engine: io.ktor.client.engine.HttpClientEngineFactory<*>, hubConfig: () -> HubConfig): HttpClient =
            HttpClient(engine) {
                expectSuccess = false
                install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true; encodeDefaults = false }) }
                install(WebSockets)
                install(HttpTimeout) {
                    requestTimeoutMillis = 8_000
                    connectTimeoutMillis = 4_000
                }
                defaultRequest {
                    val token = hubConfig().apiToken
                    if (token.isNotBlank()) header(HttpHeaders.Authorization, "Bearer $token")
                }
            }
    }
}

