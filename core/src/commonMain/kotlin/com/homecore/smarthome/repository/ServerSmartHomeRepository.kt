package com.homecore.smarthome.repository

import com.homecore.smarthome.debug.DebugLogger
import com.homecore.smarthome.debug.LogChannel
import com.homecore.smarthome.debug.LogDirection
import com.homecore.smarthome.entity.DeviceEntry
import com.homecore.smarthome.entity.EntityEntry
import com.homecore.smarthome.entity.EntityState
import com.homecore.smarthome.entity.EntityToSmartDevice
import com.homecore.smarthome.entity.LegacyIntegrationBridge
import com.homecore.smarthome.entity.LegacyKeys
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
import com.homecore.smarthome.model.apply
import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.content.TextContent
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlin.time.TimeSource

/**
 * Client mode: the app talks to a HomeCore server (or any server speaking the Home Assistant WebSocket API) at
 * `ws(s)://host:port/api/websocket` with the token from [hubConfig] (a long-lived token, e.g. from QR pairing).
 *
 * - `auth` → registries (`config/device_registry/list`, `config/entity_registry/list`) → `subscribe_entities`;
 *   the compressed `a`/`c`/`r` events keep [entities] current and [devices] is projected with [EntityToSmartDevice].
 * - Commands become `call_service` on the device's main entity ([LegacyIntegrationBridge.serviceCallFor]).
 * - The connection is kept alive with exponential back-off (1 s … 30 s) after any failure.
 *
 * Scenes and automations live on the server and are not edited from here yet (Phase 1). Camera URLs arrive with
 * credentials removed by the server, so cameras that need a password do not play in this mode yet.
 */
class ServerSmartHomeRepository(
    private val scope: CoroutineScope,
    private val logger: DebugLogger,
    private val hubConfig: () -> HubConfig,
    private val client: HttpClient,
    private val initialBackoffMs: Long = 1_000,
    private val maxBackoffMs: Long = 30_000,
    private val requestTimeoutMs: Long = 10_000,
) : SmartHomeRepository {

    override val source = RepositorySource.LIVE
    private val json = Json { ignoreUnknownKeys = true }

    private val _entities = MutableStateFlow<Map<String, EntityState>>(emptyMap())
    override val entities: StateFlow<Map<String, EntityState>> = _entities.asStateFlow()
    private val _devices = MutableStateFlow<List<SmartDevice>>(emptyList())
    override val devices: StateFlow<List<SmartDevice>> = _devices.asStateFlow()
    private val _scenes = MutableStateFlow<List<SmartScene>>(emptyList())
    override val scenes: StateFlow<List<SmartScene>> = _scenes.asStateFlow()
    private val _automations = MutableStateFlow<List<AutomationRule>>(emptyList())
    override val automations: StateFlow<List<AutomationRule>> = _automations.asStateFlow()
    private val _connection = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    override val connectionState: StateFlow<ConnectionState> = _connection.asStateFlow()

    private val registryDevices = MutableStateFlow<Map<String, DeviceEntry>>(emptyMap())
    private val registryEntities = MutableStateFlow<Map<String, EntityEntry>>(emptyMap())

    private var sessionJob: Job? = null
    private val lock = Mutex()
    private var requests: Channel<String>? = null
    private val pending = HashMap<Long, CompletableDeferred<JsonElement>>()
    private var nextId = 1L
    private var registryRefresh: Job? = null
    private val eventListeners = HashMap<Long, EventSubscriber>()

    /** A live `subscribe_events` listener: [onEvent] gets each event, [onClose] ends the subscriber's flow. */
    private class EventSubscriber(val onEvent: (JsonObject) -> Unit, val onClose: () -> Unit)

    /** Live server connection, for the config screens ([com.homecore.smarthome.hub.ServerHubApi]). */
    val isConnected: Boolean get() = requests != null

    private val _sessionEpoch = MutableStateFlow(0L)
    /** Incremented on every successful authentication: a new session (reconnect, or another user's token). */
    val sessionEpoch: Long get() = _sessionEpoch.value

    /** Sends one WebSocket command and returns its `result` (throws with the server's message on failure). */
    suspend fun command(type: String, body: JsonObject = JsonObject(emptyMap())): JsonElement =
        request(type) { body.forEach { (k, v) -> if (k != "id" && k != "type") put(k, v) } }

    /**
     * `subscribe_events` ([eventType] null = all) for as long as the flow is collected. The flow completes when the
     * connection drops (the server forgets the subscription); collect again after reconnecting to resubscribe.
     * Events are buffered up to [EVENT_BUFFER]; beyond that the oldest are dropped rather than blocking the socket.
     */
    fun subscribeEvents(eventType: String?): Flow<JsonObject> =
        subscribe("subscribe_events", if (eventType != null) buildJsonObject { put("event_type", eventType) } else JsonObject(emptyMap()))

    /**
     * Any subscribing command (`subscribe_events`, `logbook/subscribe`, `homecore/mobile/subscribe_notifications`): the flow
     * carries the `event` of each push. Same lifetime and buffering as [subscribeEvents].
     */
    fun subscribe(type: String, body: JsonObject = JsonObject(emptyMap())): Flow<JsonObject> = kotlinx.coroutines.flow.callbackFlow {
        var subId: Long? = null
        request(type, onId = { id ->
            subId = id
            eventListeners[id] = EventSubscriber(onEvent = { ev -> trySend(ev) }, onClose = { close() })
        }) { body.forEach { (k, v) -> if (k != "id" && k != "type") put(k, v) } }
        awaitClose {
            val id = subId ?: return@awaitClose
            scope.launch {
                lock.withLock { eventListeners.remove(id) }
                runCatching { request("unsubscribe_events") { put("subscription", id) } }
            }
        }
    }.buffer(EVENT_BUFFER, BufferOverflow.DROP_OLDEST)

    override suspend fun connect() {
        sessionJob?.cancel()
        _connection.value = ConnectionState.Connecting
        sessionJob = scope.launch { sessionLoop() }
        withTimeoutOrNull(8_000) {
            connectionState.first { it is ConnectionState.Connected || it is ConnectionState.Error || it == ConnectionState.AuthFailed }
        }
    }

    override suspend fun disconnect() {
        sessionJob?.cancel()
        sessionJob = null
        registryRefresh?.cancel()
        registryRefresh = null
        failPending("Disconnected")
        _connection.value = ConnectionState.Disconnected
    }

    // ------------------------------------------------------------------ session

    private suspend fun sessionLoop() {
        var backoff = initialBackoffMs
        while (scope.isActive) {
            val cfg = hubConfig()
            try {
                if (cfg.apiToken.isBlank()) throw CommandFailedException("Pair with the server or paste an access token")
                logger.log(LogChannel.WS, LogDirection.OUT, "Connecting ${cfg.haWebSocketUrl}", source = source)
                client.webSocket(urlString = cfg.haWebSocketUrl) {
                    val out = Channel<String>(Channel.UNLIMITED)
                    val sender = launch { for (msg in out) send(Frame.Text(msg)) }
                    try {
                        for (frame in incoming) {
                            if (frame !is Frame.Text) continue
                            val msg = runCatching { json.parseToJsonElement(frame.readText()).jsonObject }.getOrNull() ?: continue
                            when (msg.str("type")) {
                                "auth_required" -> out.send(buildJsonObject { put("type", "auth"); put("access_token", cfg.apiToken) }.toString())
                                "auth_ok" -> {
                                    lock.withLock {
                                        this@ServerSmartHomeRepository.requests = out
                                        _sessionEpoch.value = _sessionEpoch.value + 1
                                    }
                                    backoff = initialBackoffMs
                                    launch { initialSync() }
                                }
                                "auth_invalid" -> throw AuthRejectedException()
                                "result", "pong" -> {
                                    val id = (msg["id"] as? JsonPrimitive)?.longOrNull ?: continue
                                    val deferred = lock.withLock { pending.remove(id) } ?: continue
                                    if (msg.str("type") == "pong" || (msg["success"] as? JsonPrimitive)?.content == "true") {
                                        deferred.complete(msg["result"] ?: JsonNull)
                                    } else {
                                        val error = msg["error"] as? JsonObject
                                        deferred.completeExceptionally(CommandFailedException(error?.str("message") ?: "Server error", error?.str("code")))
                                    }
                                }
                                "event" -> {
                                    val subId = (msg["id"] as? JsonPrimitive)?.longOrNull
                                    val ev = msg["event"] as? JsonObject ?: continue
                                    val listener = subId?.let { lock.withLock { eventListeners[it] } }
                                    if (listener != null) listener.onEvent(ev) else onEntityEvent(ev)
                                }
                            }
                        }
                    } finally {
                        sender.cancel()
                        lock.withLock { this@ServerSmartHomeRepository.requests = null }
                    }
                }
                throw CommandFailedException("Connection closed")
            } catch (e: CancellationException) {
                throw e
            } catch (e: AuthRejectedException) {
                // Retrying with the same token cannot succeed: stop, and let the app ask for a new pairing.
                failPending("The server rejected the access token")
                _connection.value = ConnectionState.AuthFailed
                logger.log(LogChannel.WS, LogDirection.ERROR, "HomeCore server rejected the access token; not retrying", source = source)
                return
            } catch (e: Exception) {
                failPending(e.message ?: "Connection closed")
                _connection.value = ConnectionState.Error(e.message ?: "HomeCore server unreachable")
                logger.log(LogChannel.WS, LogDirection.ERROR, "HomeCore server: ${e.message}; retry in ${backoff}ms", source = source)
            }
            delay(backoff)
            backoff = (backoff * 2).coerceAtMost(maxBackoffMs)
        }
    }

    private suspend fun initialSync() {
        try {
            loadRegistries()
            request("subscribe_entities")
            // The first `a` event follows the result; Connected once it arrived (see onEntityEvent).
        } catch (e: TimeoutCancellationException) {
            _connection.value = ConnectionState.Error("HomeCore server did not answer in time")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _connection.value = ConnectionState.Error(e.message ?: "Sync failed")
        }
    }

    private suspend fun loadRegistries() {
        val devices = (request("config/device_registry/list") as? JsonArray).orEmpty()
            .mapNotNull { (it as? JsonObject)?.let(HomeCoreServerProtocol::deviceEntry) }
        val entities = (request("config/entity_registry/list") as? JsonArray).orEmpty()
            .mapNotNull { (it as? JsonObject)?.let(HomeCoreServerProtocol::entityEntry) }
        registryDevices.value = devices.associateBy { it.id }
        registryEntities.value = entities.associateBy { it.entityId }
        project()
    }

    private fun onEntityEvent(event: JsonObject) {
        val next = HomeCoreServerProtocol.applyEntityEvent(_entities.value, event)
        _entities.value = next
        project()
        if (_connection.value !is ConnectionState.Connected) {
            _connection.value = ConnectionState.Connected(source)
            logger.log(LogChannel.WS, LogDirection.IN, "Synced ${next.size} entities → ${_devices.value.size} devices", source = source)
        }
        // A new entity the registry does not know yet: re-read the registries (at most every 2 s).
        val added = (event["a"] as? JsonObject)?.keys.orEmpty()
        if (added.any { it !in registryEntities.value } && registryRefresh?.isActive != true && _connection.value is ConnectionState.Connected) {
            registryRefresh = scope.launch {
                delay(2_000)
                runCatching { loadRegistries() }
            }
        }
    }

    private fun project() {
        _devices.value = EntityToSmartDevice.project(_entities.value, registryEntities.value, registryDevices.value)
    }

    private suspend fun request(type: String, onId: ((Long) -> Unit)? = null, body: JsonObjectBuilder.() -> Unit = {}): JsonElement {
        val deferred = CompletableDeferred<JsonElement>()
        val (out, id) = lock.withLock {
            val out = requests ?: throw CommandFailedException("Not connected to the HomeCore server")
            val id = nextId++
            pending[id] = deferred
            onId?.invoke(id)
            out to id
        }
        try {
            out.send(buildJsonObject { put("id", id); put("type", type); body() }.toString())
            return withTimeout(requestTimeoutMs) { deferred.await() }
        } finally {
            // Also after a timeout or cancellation: an answer that comes late must not find a stale entry.
            withContext(NonCancellable) { lock.withLock { pending.remove(id) } }
        }
    }

    /** Fails the requests in flight and closes the event subscriptions: the server's subscriptions die with the session. */
    private suspend fun failPending(reason: String) = lock.withLock {
        pending.values.forEach { it.completeExceptionally(CommandFailedException(reason)) }
        pending.clear()
        eventListeners.values.forEach { it.onClose() }
        eventListeners.clear()
    }

    // ------------------------------------------------------------------ SmartHomeRepository

    override suspend fun refresh(): Result<Unit> = runCatchingCancellable { loadRegistries() }

    override suspend fun sendCommand(command: DeviceCommand): Result<SmartDevice> = runCatchingCancellable {
        val device = _devices.value.firstOrNull { it.id == command.deviceId } ?: throw CommandFailedException("Unknown device ${command.deviceId}")
        val (domain, service, data) = LegacyIntegrationBridge.serviceCallFor(device, command) ?: return@runCatchingCancellable device
        val entityId = registryEntities.value.values.firstOrNull { it.deviceId == device.id && it.translationKey == LegacyKeys.MAIN }?.entityId
            ?: throw CommandFailedException("${device.name} has no controllable entity")
        request("call_service") {
            put("domain", domain)
            put("service", service)
            put("service_data", data)
            put("target", buildJsonObject { put("entity_id", entityId) })
        }
        device.apply(command)
    }

    override suspend fun runScene(sceneId: String): Result<Unit> = unsupported()
    override suspend fun setAutomationEnabled(ruleId: String, enabled: Boolean): Result<Unit> = unsupported()
    override suspend fun saveAutomation(rule: AutomationRule): Result<Unit> = unsupported()
    override suspend fun deleteAutomation(ruleId: String): Result<Unit> = unsupported()
    override suspend fun triggerAutomation(ruleId: String): Result<Unit> = unsupported()
    override fun discover(): Flow<DiscoveredDevice> = emptyFlow()
    override suspend fun pair(device: DiscoveredDevice, room: RoomId): Result<SmartDevice> =
        Result.failure(UnsupportedOperationException("Add devices on the server (Integrations)"))

    override suspend fun ping(): Result<Long> = runCatchingCancellable {
        val start = TimeSource.Monotonic.markNow()
        request("ping")
        start.elapsedNow().inWholeMilliseconds
    }

    private fun unsupported(): Result<Unit> = Result.failure(UnsupportedOperationException("Not available with a HomeCore server yet"))

    companion object {
        /**
         * Exchanges a pairing [code] (from the server's QR / pairing screen) for a long-lived access token:
         * `POST {http(s)://host:port}/api/pairing/claim`. The code is single use and valid 5 minutes.
         */
        suspend fun claimPairingCode(client: HttpClient, host: String, port: Int, useTls: Boolean, code: String, deviceName: String): Result<String> =
            claimPairing(client, host, port, useTls, code, deviceName).map { it.token }

        /** A successful pairing: the access token and, from a server that has one, the identity to verify it by later. */
        data class Pairing(val token: String, val identity: com.homecore.smarthome.system.ServerIdentity?)

        /** As [claimPairingCode], also returning the server identity the answer carries. */
        suspend fun claimPairing(client: HttpClient, host: String, port: Int, useTls: Boolean, code: String, deviceName: String): Result<Pairing> =
            runCatchingCancellable {
                val url = "${if (useTls) "https" else "http"}://$host:$port/api/pairing/claim"
                val response = client.post(url) {
                    setBody(TextContent(buildJsonObject { put("code", code.trim()); put("device_name", deviceName) }.toString(), ContentType.Application.Json))
                }
                val body = runCatching { Json.parseToJsonElement(response.bodyAsText()).jsonObject }.getOrNull()
                when (response.status.value) {
                    200 -> {
                        val token = body?.str("access_token") ?: throw CommandFailedException("Unexpected answer from the server")
                        val identity = body.str("instance_id")?.let { inst ->
                            val key = body.str("identity_key_id"); val secret = body.str("identity_secret")
                            if (key != null && secret != null) com.homecore.smarthome.system.ServerIdentity(inst, key, secret) else null
                        }
                        Pairing(token, identity)
                    }
                    429 -> throw CommandFailedException("Too many attempts, wait a minute")
                    else -> throw CommandFailedException(body?.str("message") ?: "Pairing failed (HTTP ${response.status.value})")
                }
            }

        /** Buffered events per `subscribe_events` collector (oldest dropped beyond it). */
        const val EVENT_BUFFER = 1024

        private fun JsonObject.str(k: String): String? = (this[k] as? JsonPrimitive)?.takeIf { it.isString }?.content

        /** Runs [block]; a timeout is a failure (checked before the generic cancellation, which it also is). */
        private inline fun <T> runCatchingCancellable(block: () -> T): Result<T> = try {
            Result.success(block())
        } catch (e: TimeoutCancellationException) {
            Result.failure(CommandFailedException("The HomeCore server did not answer in time"))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
}

/** The server answered `auth_invalid`: the token is no good any more. */
private class AuthRejectedException : Exception("The server rejected the access token")
