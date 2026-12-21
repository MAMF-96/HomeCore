package com.homecore.smarthome.integration.matter

import com.homecore.smarthome.debug.DebugLogger
import com.homecore.smarthome.entity.EntityServiceHandler
import com.homecore.smarthome.entity.ServiceCall
import com.homecore.smarthome.entity.States
import com.homecore.smarthome.integration.IntegrationActions
import com.homecore.smarthome.integration.entity.EntityIntegration
import com.homecore.smarthome.integration.net.JsonSocket
import com.homecore.smarthome.integration.net.JsonSocketFactory
import com.homecore.smarthome.integration.num
import com.homecore.smarthome.integration.str
import com.homecore.smarthome.model.CommandFailedException
import com.homecore.smarthome.model.IntegrationConfig
import com.homecore.smarthome.model.IntegrationHealth
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.math.roundToInt

/**
 * A Matter fabric through python-matter-server (`ws://host:5580/ws`, the sidecar in docker-compose). Nodes come from
 * `start_listening`; `attribute_updated` events keep them current, `node_added` / `node_removed` / `node_updated` change the
 * set. Entities are built by [MatterEntities]; services send cluster commands (`device_command`) or write attributes. Commissioning
 * and node removal are admin actions ([runAction]); the setup code is only sent to the server, never logged.
 */
class MatterIntegration(
    config: IntegrationConfig,
    logger: DebugLogger,
    private val sockets: JsonSocketFactory,
) : EntityIntegration(config, logger), IntegrationActions {

    override val actions: Set<String> = setOf("commission", "remove_node")

    private val nodes = LinkedHashMap<Int, MatterNode>()
    private val stateLock = Mutex()
    private var built: MatterEntities.Built = MatterEntities.Built(emptyList(), emptyMap())
    private var client: MatterClient? = null

    /** `ws://` or `wss://` (`options.scheme`), the host and port, and the WebSocket path (`options.path`, default `/ws`). */
    internal val url: String
        get() {
            val scheme = config.options["scheme"]?.lowercase()?.ifBlank { null } ?: "ws"
            require(scheme == "ws" || scheme == "wss") { "scheme must be ws or wss" }
            val path = config.options["path"]?.ifBlank { null } ?: "/ws"
            require(path.startsWith("/") && path.none { it.isWhitespace() }) { "path must start with /" }
            return "$scheme://${config.host}:${config.port}$path"
        }

    override fun registerServices() {
        publisher.service("switch", "turn_on", EntityServiceHandler { call -> onOff(call, 1); null })
        publisher.service("switch", "turn_off", EntityServiceHandler { call -> onOff(call, 0); null })
        publisher.service("switch", "toggle", EntityServiceHandler { call -> onOff(call, 2); null })
        publisher.service("light", "turn_on", EntityServiceHandler { call -> lightCall(call, on = true); null })
        publisher.service("light", "turn_off", EntityServiceHandler { call -> lightCall(call, on = false); null })
        publisher.service("light", "toggle", EntityServiceHandler { call -> onOff(call, 2); null })
        publisher.service("lock", "lock", EntityServiceHandler { call -> lockCall(call, lock = true); null })
        publisher.service("lock", "unlock", EntityServiceHandler { call -> lockCall(call, lock = false); null })
        publisher.service("cover", "open_cover", EntityServiceHandler { call -> coverCall(call, "UpOrOpen"); null })
        publisher.service("cover", "close_cover", EntityServiceHandler { call -> coverCall(call, "DownOrClose"); null })
        publisher.service("cover", "stop_cover", EntityServiceHandler { call -> coverCall(call, "StopMotion"); null })
        publisher.service("cover", "set_cover_position", EntityServiceHandler { call -> coverPosition(call); null })
        publisher.service("climate", "set_hvac_mode", EntityServiceHandler { call -> climateHvac(call); null })
        publisher.service("climate", "set_temperature", EntityServiceHandler { call -> climateTemperature(call); null })
    }

    override suspend fun CoroutineScope.run() {
        var failures = 0
        while (isActive) {
            try {
                session()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                failures++
                _health.value = IntegrationHealth.Failed(safeMessage(e))
                publisher.markUnavailable()
                delay((1_000L shl failures.coerceAtMost(5)).coerceAtMost(30_000))
            }
        }
    }

    private suspend fun session() {
        val socket: JsonSocket = sockets.open(url, CONNECT_TIMEOUT_MS)
        try {
            val info = MatterProtocol.parse(socket.receive() ?: throw MatterException("python-matter-server closed the connection"))
            val schema = MatterProtocol.checkServerInfo(info)
            val mc = MatterClient(socket).also { client = it }
            coroutineScope {
                val pump = launch { mc.pump() }
                // Attribute bursts are batched: one entity rebuild per ~100 ms instead of one per event.
                val dirty = Channel<Unit>(Channel.CONFLATED)
                val rebuildJob = launch {
                    for (ignored in dirty) {
                        delay(REBUILD_DEBOUNCE_MS)
                        dirty.tryReceive()
                        stateLock.withLock { rebuild() }
                    }
                }
                try {
                    readNodes(mc)
                    _health.value = IntegrationHealth.Online
                    log("${config.name} connected (python-matter-server schema $schema, ${nodes.size} nodes)")
                    for (event in mc.events) {
                        onEvent(event, dirty)
                        if (mc.takeDropped()) readNodes(mc)
                    }
                    throw MatterException("python-matter-server connection closed")
                } finally {
                    pump.cancel()
                    rebuildJob.cancel()
                    client = null
                }
            }
        } finally {
            withContext(NonCancellable) { socket.close() }
        }
    }

    private suspend fun readNodes(mc: MatterClient) {
        val list = mc.request("start_listening") as? JsonArray ?: JsonArray(emptyList())
        stateLock.withLock {
            nodes.clear()
            MatterProtocol.nodes(list).forEach { nodes[it.nodeId] = it }
            rebuild()
        }
    }

    private suspend fun onEvent(message: JsonObject, dirty: Channel<Unit>) {
        val e = MatterProtocol.event(message) ?: return
        when (e.name) {
            "attribute_updated" -> {
                val (nodeId, path, value) = MatterProtocol.attributeUpdate(e.data) ?: return
                val applied = stateLock.withLock {
                    val node = nodes[nodeId] ?: return@withLock false
                    node.attributes[path] = value
                    true
                }
                if (applied) dirty.trySend(Unit)
            }
            "node_added", "node_updated" -> {
                val node = (e.data as? JsonObject)?.let(MatterProtocol::node) ?: return
                stateLock.withLock {
                    nodes[node.nodeId] = node
                    rebuild()
                }
            }
            "node_removed" -> {
                val id = (e.data as? JsonPrimitive)?.content?.toIntOrNull()
                    ?: (e.data as? JsonObject)?.num("node_id")?.toInt() ?: return
                stateLock.withLock {
                    nodes.remove(id)
                    rebuild()
                }
            }
            else -> Unit
        }
    }

    /** Re-publishes entities from [nodes]; caller holds [stateLock]. */
    private fun rebuild() {
        built = MatterEntities.build(nodes.values)
        publisher.sync(built.specs)
    }

    // ------------------------------------------------------------------ commands

    private fun actionFor(entityId: String): MatterAction {
        val (localId, key) = publisher.refOf(entityId) ?: throw CommandFailedException("$entityId is not a Matter entity")
        return built.actions["$localId#$key"] ?: throw CommandFailedException("$entityId cannot be controlled")
    }

    private suspend fun send(command: String, args: Map<String, JsonElement>) {
        val mc = client ?: throw CommandFailedException("Matter fabric not connected")
        try {
            mc.request(command, args)
        } catch (e: MatterException) {
            throw CommandFailedException(e.message ?: "Matter command failed")
        }
    }

    private suspend fun cluster(
        nodeId: Int, endpoint: Int, cluster: Int, command: String, payload: JsonObject = JsonObject(emptyMap()), timedMs: Int? = null,
    ) = send("device_command", MatterProtocol.deviceCommand(nodeId, endpoint, cluster, command, payload, timedMs))

    private suspend fun eachEntity(call: ServiceCall, block: suspend (String) -> Unit) {
        var first: Throwable? = null
        for (entityId in call.entityIds) {
            try {
                block(entityId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (first == null) first = e
            }
        }
        first?.let { throw it }
    }

    /** OnOff cluster command: 0 Off, 1 On, 2 Toggle. */
    private suspend fun onOff(call: ServiceCall, command: Int) {
        eachEntity(call) { entityId ->
            val a = actionFor(entityId)
            val name = when (command) { 0 -> "Off"; 1 -> "On"; else -> "Toggle" }
            cluster(a.nodeId, a.endpoint, MatterProtocol.CLUSTER_ON_OFF, name)
        }
    }

    private suspend fun lightCall(call: ServiceCall, on: Boolean) {
        eachEntity(call) { entityId ->
            val a = actionFor(entityId) as? MatterAction.Light ?: throw CommandFailedException("$entityId is not a light")
            if (!on) {
                cluster(a.nodeId, a.endpoint, MatterProtocol.CLUSTER_ON_OFF, "Off")
                return@eachEntity
            }
            val transition = ((call.data.num("transition") ?: 0.0) * 10).roundToInt().coerceIn(0, 65_534)
            val brightness = call.data.num("brightness") ?: call.data.num("brightness_pct")?.let { it * 255 / 100 }
            val kelvin = call.data.num("color_temp_kelvin") ?: call.data.num("kelvin")
            if (brightness != null && a.level) {
                val level = (brightness * 254 / 255).roundToInt().coerceIn(1, 254)
                cluster(a.nodeId, a.endpoint, MatterProtocol.CLUSTER_LEVEL, "MoveToLevelWithOnOff", buildJsonObject {
                    put("level", level); put("transitionTime", transition); put("optionsMask", 0); put("optionsOverride", 0)
                })
            } else {
                cluster(a.nodeId, a.endpoint, MatterProtocol.CLUSTER_ON_OFF, "On")
            }
            if (kelvin != null && a.color && kelvin > 0) {
                val mireds = (1_000_000 / kelvin).roundToInt().coerceIn(1, 65_279)
                cluster(a.nodeId, a.endpoint, MatterProtocol.CLUSTER_COLOR, "MoveToColorTemperature", buildJsonObject {
                    put("colorTemperatureMireds", mireds); put("transitionTime", transition); put("optionsMask", 0); put("optionsOverride", 0)
                })
            }
        }
    }

    private suspend fun lockCall(call: ServiceCall, lock: Boolean) {
        eachEntity(call) { entityId ->
            val a = actionFor(entityId) as? MatterAction.Lock ?: throw CommandFailedException("$entityId is not a lock")
            // Door Lock commands are timed interactions; an optional PIN (`code`) goes in as the PINCode octet string (base64 on the wire).
            val code = call.data.str("code")?.takeIf { it.isNotEmpty() }
            if (code != null && (code.length !in 4..10 || code.any { it !in '0'..'9' })) throw CommandFailedException("code must be 4 to 10 digits")
            val payload = if (code == null) JsonObject(emptyMap()) else buildJsonObject { put("PINCode", encodePin(code)) }
            cluster(a.nodeId, a.endpoint, MatterProtocol.CLUSTER_DOOR_LOCK, if (lock) "LockDoor" else "UnlockDoor", payload, LOCK_TIMED_REQUEST_MS)
        }
    }

    @OptIn(kotlin.io.encoding.ExperimentalEncodingApi::class)
    private fun encodePin(code: String): String = kotlin.io.encoding.Base64.encode(code.encodeToByteArray())

    private suspend fun coverCall(call: ServiceCall, command: String) {
        eachEntity(call) { entityId ->
            val a = actionFor(entityId) as? MatterAction.Cover ?: throw CommandFailedException("$entityId is not a cover")
            cluster(a.nodeId, a.endpoint, MatterProtocol.CLUSTER_WINDOW_COVERING, command)
        }
    }

    /** `cover.set_cover_position` (`position`, percent open): Matter's lift value is percent closed, in hundredths. */
    private suspend fun coverPosition(call: ServiceCall) {
        val position = call.data.num("position") ?: throw CommandFailedException("position is required")
        if (position < 0 || position > 100) throw CommandFailedException("position must be 0..100")
        eachEntity(call) { entityId ->
            val a = actionFor(entityId) as? MatterAction.Cover ?: throw CommandFailedException("$entityId is not a cover")
            val closed100ths = ((100 - position) * 100).roundToInt()
            cluster(a.nodeId, a.endpoint, MatterProtocol.CLUSTER_WINDOW_COVERING, "GoToLiftPercentage", buildJsonObject { put("liftPercent100thsValue", closed100ths) })
        }
    }

    private suspend fun climateHvac(call: ServiceCall) {
        val hvac = call.data.str("hvac_mode") ?: throw CommandFailedException("hvac_mode is required")
        val mode = MatterProtocol.SYSTEM_MODES.entries.firstOrNull { it.value == hvac }?.key
            ?: throw CommandFailedException("Unsupported hvac_mode $hvac")
        eachEntity(call) { entityId ->
            val a = actionFor(entityId) as? MatterAction.Climate ?: throw CommandFailedException("$entityId is not a thermostat")
            send("write_attribute", MatterProtocol.writeAttribute(a.nodeId, a.endpoint, MatterProtocol.CLUSTER_THERMOSTAT, MatterProtocol.ATTR_THERMOSTAT_SYSTEM_MODE, JsonPrimitive(mode)))
        }
    }

    private suspend fun climateTemperature(call: ServiceCall) {
        val temperature = call.data.num("temperature") ?: throw CommandFailedException("temperature is required")
        eachEntity(call) { entityId ->
            val a = actionFor(entityId) as? MatterAction.Climate ?: throw CommandFailedException("$entityId is not a thermostat")
            val attribute = if (publisher.runtime.states[entityId]?.state == "cool") MatterProtocol.ATTR_THERMOSTAT_COOL_SETPOINT else MatterProtocol.ATTR_THERMOSTAT_HEAT_SETPOINT
            send("write_attribute", MatterProtocol.writeAttribute(a.nodeId, a.endpoint, MatterProtocol.CLUSTER_THERMOSTAT, attribute, JsonPrimitive((temperature * 100).roundToInt())))
        }
    }

    override suspend fun runAction(action: String, params: JsonObject): JsonObject {
        val mc = client ?: throw CommandFailedException("Matter fabric not connected")
        return when (action) {
            "commission" -> {
                val code = params.str("code")?.trim().orEmpty()
                if (code.isEmpty() || code.length > 200) throw CommandFailedException("code (the pairing code) is required")
                val node = try {
                    mc.request("commission_with_code", mapOf("code" to JsonPrimitive(code)), timeoutMs = COMMISSION_TIMEOUT_MS)
                } catch (e: MatterException) {
                    throw CommandFailedException(e.message ?: "Commissioning failed")
                }
                val commissioned = (node as? JsonObject)?.let(MatterProtocol::node) ?: throw CommandFailedException("The server did not return a node")
                stateLock.withLock {
                    nodes[commissioned.nodeId] = commissioned
                    rebuild()
                }
                JsonObject(mapOf("action" to JsonPrimitive(action), "node_id" to JsonPrimitive(commissioned.nodeId)))
            }
            "remove_node" -> {
                val nodeId = params.num("node_id")?.toInt() ?: throw CommandFailedException("node_id is required")
                try {
                    mc.request("remove_node", MatterProtocol.nodeArgs(nodeId))
                } catch (e: MatterException) {
                    throw CommandFailedException(e.message ?: "Removing the node failed")
                }
                stateLock.withLock {
                    nodes.remove(nodeId)
                    rebuild()
                }
                JsonObject(mapOf("action" to JsonPrimitive(action), "node_id" to JsonPrimitive(nodeId)))
            }
            else -> throw CommandFailedException("Unknown Matter action $action")
        }
    }

    override suspend fun onStop() {
        client = null
    }

    companion object {
        const val CONNECT_TIMEOUT_MS = 10_000L
        const val LOCK_TIMED_REQUEST_MS = 10_000
        const val REBUILD_DEBOUNCE_MS = 100L
        /** Commissioning (BLE / Wi-Fi / Thread joining, attestation, interview) takes minutes on a slow network. */
        const val COMMISSION_TIMEOUT_MS = 180_000L
    }
}
