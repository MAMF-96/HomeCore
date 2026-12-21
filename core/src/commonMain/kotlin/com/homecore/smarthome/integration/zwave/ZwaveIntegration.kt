package com.homecore.smarthome.integration.zwave

import com.homecore.smarthome.debug.DebugLogger
import com.homecore.smarthome.entity.ServiceCall
import com.homecore.smarthome.entity.EntityServiceHandler
import com.homecore.smarthome.entity.States
import com.homecore.smarthome.integration.IntegrationActions
import com.homecore.smarthome.integration.entity.EntityIntegration
import com.homecore.smarthome.integration.net.JsonSocket
import com.homecore.smarthome.integration.net.JsonSocketFactory
import com.homecore.smarthome.integration.num
import com.homecore.smarthome.integration.obj
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import com.homecore.smarthome.integration.str
import com.homecore.smarthome.model.CommandFailedException
import com.homecore.smarthome.model.IntegrationConfig
import com.homecore.smarthome.model.IntegrationHealth
import kotlin.concurrent.Volatile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlin.math.roundToInt

/**
 * A Z-Wave network through zwave-js-server (`ws://host:3000`, the Z-Wave JS UI / Docker sidecar). It reads every node with
 * `start_listening`, applies `value updated` events, and re-reads the whole network on structural events (node / value added or
 * removed), debounced so a burst of events costs one resync and one entity rebuild. Entities are built by [ZwaveEntities]; the
 * standard services write through `node.set_value`. Inclusion (with the S2 grant / DSK PIN callbacks), exclusion and raw
 * `set_value` / `refresh_value` are admin actions ([runAction]); there is no global `zwave_js.*` service, so a second Z-Wave
 * integration never overwrites or removes the first one's handlers. The socket is reconnected with back-off when it drops.
 */
class ZwaveIntegration(
    config: IntegrationConfig,
    logger: DebugLogger,
    private val sockets: JsonSocketFactory,
) : EntityIntegration(config, logger), IntegrationActions {

    override val actions: Set<String> = setOf(
        "start_inclusion", "enter_dsk_pin", "stop_inclusion", "start_exclusion", "stop_exclusion", "refresh_node", "set_value", "refresh_value",
    )

    private val nodes = LinkedHashMap<Int, ZwaveNode>()
    private val stateLock = Mutex()
    private var built: ZwaveEntities.Built = ZwaveEntities.Built(emptyList(), emptyMap())
    @Volatile private var client: ZwaveClient? = null
    @Volatile private var sessionScope: CoroutineScope? = null

    // S2 inclusion: the PIN an admin gave (kept for one inclusion window) and the DSK the controller is waiting on.
    private val s2Lock = Mutex()
    private var inclusionPin: String? = null
    private var pinExpiry: Job? = null
    private var awaitingDsk: String? = null
    private var dskTimeout: Job? = null

    /** `ws://` or `wss://` (`options.scheme`), the host and port, and the WebSocket path (`options.path`, default `/`). */
    internal val url: String
        get() {
            val scheme = config.options["scheme"]?.lowercase()?.ifBlank { null } ?: "ws"
            require(scheme == "ws" || scheme == "wss") { "scheme must be ws or wss" }
            val path = config.options["path"]?.ifBlank { null } ?: "/"
            require(path.startsWith("/") && path.none { it.isWhitespace() }) { "path must start with /" }
            return "$scheme://${config.host}:${config.port}$path"
        }

    override fun registerServices() {
        publisher.service("switch", "turn_on") { call -> switchCall(call, true); null }
        publisher.service("switch", "turn_off") { call -> switchCall(call, false); null }
        publisher.service("switch", "toggle") { call -> switchCall(call, null); null }
        publisher.service("light", "turn_on") { call -> lightCall(call, on = true); null }
        publisher.service("light", "turn_off") { call -> lightCall(call, on = false); null }
        publisher.service("light", "toggle") { call -> lightCall(call, on = null); null }
        publisher.service("lock", "lock", EntityServiceHandler { call -> lockCall(call, true); null })
        publisher.service("lock", "unlock", EntityServiceHandler { call -> lockCall(call, false); null })
        publisher.service("climate", "set_hvac_mode", EntityServiceHandler { call -> climateHvacCall(call); null })
        publisher.service("climate", "set_temperature", EntityServiceHandler { call -> climateTemperatureCall(call); null })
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

    /** One connection: handshake, read the network, then apply events until the socket closes. */
    private suspend fun session() {
        val socket: JsonSocket = sockets.open(url, CONNECT_TIMEOUT_MS)
        try {
            val version = ZwaveProtocol.parseVersion(socket.receive() ?: throw ZwaveException("zwave-js-server closed the connection"))
            val schema = ZwaveProtocol.negotiate(version)
            val zc = ZwaveClient(socket).also { client = it }
            coroutineScope {
                sessionScope = this
                val pump = launch { zc.pump() }
                // Structure changes and value updates are coalesced: one resync / one rebuild per burst.
                val resync = Channel<Unit>(Channel.CONFLATED)
                val dirty = Channel<Unit>(Channel.CONFLATED)
                val resyncJob = launch {
                    for (ignored in resync) {
                        delay(RESYNC_DEBOUNCE_MS)
                        resync.tryReceive()
                        readNetwork(zc)
                    }
                }
                val rebuildJob = launch {
                    for (ignored in dirty) {
                        delay(REBUILD_DEBOUNCE_MS)
                        dirty.tryReceive()
                        stateLock.withLock { rebuild() }
                    }
                }
                try {
                    zc.request("initialize", ZwaveProtocol.initializeFields(schema))
                    readNetwork(zc)
                    _health.value = IntegrationHealth.Online
                    log("${config.name} connected (zwave-js-server schema $schema, ${nodes.size} nodes)")
                    for (event in zc.events) {
                        onEvent(event, zc, resync, dirty)
                        if (zc.takeDropped()) resync.trySend(Unit)
                    }
                    throw ZwaveException("zwave-js-server connection closed")
                } finally {
                    pump.cancel()
                    resyncJob.cancel()
                    rebuildJob.cancel()
                    withContext(NonCancellable) { clearInclusion() }
                    sessionScope = null
                    client = null
                }
            }
        } finally {
            withContext(NonCancellable) { socket.close() }
        }
    }

    private suspend fun readNetwork(zc: ZwaveClient) {
        val state = zc.request("start_listening").let { it["state"] as? JsonObject ?: it }
        stateLock.withLock {
            nodes.clear()
            ZwaveProtocol.nodes(state).forEach { nodes[it.nodeId] = it }
            rebuild()
        }
    }

    private suspend fun onEvent(message: JsonObject, zc: ZwaveClient, resync: Channel<Unit>, dirty: Channel<Unit>) {
        val e = ZwaveProtocol.event(message)
        val node = e.nodeId
        when {
            e.name == "value updated" -> {
                val (id, value) = ZwaveProtocol.valueUpdate(e) ?: return
                val applied = stateLock.withLock {
                    val existing = node?.let { nodes[it]?.values?.get(id.key) } ?: return@withLock false
                    existing.value = value
                    true
                }
                if (applied) dirty.trySend(Unit) else resync.trySend(Unit)
            }
            e.name in ZwaveProtocol.STRUCTURE_EVENTS -> {
                if (e.name == "node added") clearInclusion()
                resync.trySend(Unit)
            }
            e.source == "controller" && e.name == "grant security classes" -> grantSecurityClasses(e, zc)
            e.source == "controller" && e.name == "validate dsk and enter pin" -> onDskRequested(e, zc)
            e.source == "controller" && e.name in INCLUSION_END_EVENTS -> clearInclusion()
            node != null && e.name in STATUS_EVENTS -> {
                stateLock.withLock { nodes[node]?.status = STATUS_EVENTS.getValue(e.name) }
                dirty.trySend(Unit)
            }
            else -> Unit
        }
    }

    // ------------------------------------------------------------------ S2 inclusion callbacks

    /** The controller asks which security classes to grant: grant what the joining node requested. */
    private fun grantSecurityClasses(e: ZwaveProtocol.Event, zc: ZwaveClient) {
        val grant = ZwaveProtocol.inclusionGrant(e.args.obj("requested") ?: e.args)
        sessionScope?.launch {
            try {
                zc.request("controller.grant_security_classes", mapOf("inclusionGrant" to grant))
            } catch (ex: ZwaveException) {
                log("${config.name}: granting security classes failed: ${safeMessage(ex)}")
            }
        }
    }

    /** The node's DSK needs its PIN: use the one the admin supplied, or wait [DSK_TIMEOUT_MS] for `enter_dsk_pin`, then abort. */
    private suspend fun onDskRequested(e: ZwaveProtocol.Event, zc: ZwaveClient) {
        val pin = s2Lock.withLock {
            val known = inclusionPin
            if (known == null) {
                awaitingDsk = e.args.str("dsk") ?: ""
                dskTimeout?.cancel()
                dskTimeout = sessionScope?.launch {
                    delay(DSK_TIMEOUT_MS)
                    val expired = s2Lock.withLock { (awaitingDsk != null).also { awaitingDsk = null } }
                    if (expired) {
                        log("${config.name}: no DSK PIN entered in time; inclusion aborted")
                        runCatching { zc.request("controller.stop_inclusion") }
                    }
                }
            }
            known
        }
        if (pin != null) submitPin(zc, pin)
    }

    private suspend fun submitPin(zc: ZwaveClient, pin: String) {
        try {
            zc.request("controller.validate_dsk_and_enter_pin", mapOf("pin" to JsonPrimitive(pin)))
        } catch (ex: ZwaveException) {
            throw CommandFailedException(safeMessage(ex))
        } finally {
            clearInclusion()
        }
    }

    private suspend fun clearInclusion() = s2Lock.withLock {
        inclusionPin = null
        awaitingDsk = null
        pinExpiry?.cancel(); pinExpiry = null
        dskTimeout?.cancel(); dskTimeout = null
    }

    private suspend fun rememberPin(pin: String) = s2Lock.withLock {
        inclusionPin = pin
        pinExpiry?.cancel()
        pinExpiry = sessionScope?.launch {
            delay(DSK_TIMEOUT_MS * 2)
            s2Lock.withLock { inclusionPin = null }
        }
    }

    /** Re-publishes entities from [nodes]; caller holds [stateLock]. */
    private fun rebuild() {
        built = ZwaveEntities.build(nodes.values)
        publisher.sync(built.specs)
    }

    // ------------------------------------------------------------------ commands

    private suspend fun write(nodeId: Int, valueId: ZwaveValueId, value: JsonElement) {
        val zc = client ?: throw CommandFailedException("Z-Wave network not connected")
        try {
            zc.request("node.set_value", ZwaveProtocol.setValueFields(nodeId, valueId.toJson(), value))
        } catch (e: ZwaveException) {
            throw CommandFailedException(e.message ?: "Z-Wave command failed")
        }
        // Applied at once so the entity follows the command; the node's own report corrects it. A target value also moves
        // the matching current value (zwave-js reports the state there).
        stateLock.withLock {
            val node = nodes[nodeId]
            node?.values?.get(valueId.key)?.value = value
            val current = when (valueId.property.content) { "targetValue" -> "currentValue"; "targetMode" -> "currentMode"; "targetColor" -> "currentColor"; else -> null }
            if (current != null) node?.values?.get(ZwaveValueId(valueId.commandClass, valueId.endpoint, JsonPrimitive(current), valueId.propertyKey).key)?.value = value
            rebuild()
        }
    }

    private fun actionFor(entityId: String): Pair<String, ZwaveAction> {
        val (localId, key) = publisher.refOf(entityId) ?: throw CommandFailedException("$entityId is not a Z-Wave entity")
        val action = built.actions["$localId#$key"] ?: throw CommandFailedException("$entityId cannot be controlled")
        return localId to action
    }

    private fun isOn(entityId: String): Boolean = publisher.runtime.states[entityId]?.state == States.ON

    private suspend fun switchCall(call: ServiceCall, on: Boolean?) {
        forEachEntity(call) { entityId ->
            val target = when (val a = actionFor(entityId).second) {
                is ZwaveAction.Binary -> a
                else -> throw CommandFailedException("$entityId is not a switch")
            }
            write(target.nodeId, target.target, JsonPrimitive(on ?: !isOn(entityId)))
        }
    }

    private suspend fun lightCall(call: ServiceCall, on: Boolean?) {
        forEachEntity(call) { entityId ->
            val target = actionFor(entityId).second as? ZwaveAction.Level ?: throw CommandFailedException("$entityId is not a dimmer")
            val turnOn = on ?: !isOn(entityId)
            if (!turnOn) {
                write(target.nodeId, target.target, JsonPrimitive(0))
                return@forEachEntity
            }
            val pct = call.data.num("brightness_pct") ?: call.data.num("brightness")?.let { it * 100 / 255.0 }
            write(target.nodeId, target.target, JsonPrimitive(pct?.let { (it * 99 / 100).roundToInt().coerceIn(1, 99) } ?: 99))
            (call.data["rgb_color"] as? kotlinx.serialization.json.JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.doubleOrNull?.roundToInt() }
                ?.takeIf { it.size == 3 }?.let { rgb ->
                    listOf(ZwaveProtocol.COLOR_RED, ZwaveProtocol.COLOR_GREEN, ZwaveProtocol.COLOR_BLUE).forEachIndexed { i, k ->
                        target.color[k]?.let { write(target.nodeId, it, JsonPrimitive(rgb[i].coerceIn(0, 255))) }
                    }
                }
        }
    }

    private suspend fun lockCall(call: ServiceCall, lock: Boolean) {
        forEachEntity(call) { entityId ->
            val target = actionFor(entityId).second as? ZwaveAction.Lock ?: throw CommandFailedException("$entityId is not a lock")
            write(target.nodeId, target.target, JsonPrimitive(if (lock) ZwaveProtocol.LOCK_SECURED else ZwaveProtocol.LOCK_UNSECURED))
        }
    }

    private suspend fun climateHvacCall(call: ServiceCall) {
        val hvac = call.data.str("hvac_mode") ?: throw CommandFailedException("hvac_mode is required")
        val mode = ZwaveProtocol.HVAC_MODES.entries.firstOrNull { it.value == hvac }?.key ?: throw CommandFailedException("Unsupported hvac_mode $hvac")
        forEachEntity(call) { entityId ->
            val target = actionFor(entityId).second as? ZwaveAction.Climate ?: throw CommandFailedException("$entityId is not a thermostat")
            write(target.nodeId, target.mode ?: throw CommandFailedException("$entityId cannot change its mode"), JsonPrimitive(mode))
        }
    }

    private suspend fun climateTemperatureCall(call: ServiceCall) {
        val temperature = call.data.num("temperature") ?: throw CommandFailedException("temperature is required")
        forEachEntity(call) { entityId ->
            val target = actionFor(entityId).second as? ZwaveAction.Climate ?: throw CommandFailedException("$entityId is not a thermostat")
            val setpoint = if (publisher.runtime.states[entityId]?.state == "cool") target.cool else target.heat
            write(target.nodeId, setpoint ?: throw CommandFailedException("$entityId has no setpoint for this mode"), JsonPrimitive(temperature))
        }
    }

    private suspend fun forEachEntity(call: ServiceCall, block: suspend (String) -> Unit) {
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

    /**
     * Admin action `set_value`: `node_id`, `command_class`, `endpoint` (default 0), `property`, `property_key` (optional),
     * `value`. Only a value the node reported as writeable is written, and its type must fit the value's metadata.
     */
    private suspend fun nodeSetValue(data: JsonObject) {
        val (nodeId, id) = valueRef(data)
        val value = data["value"] as? JsonPrimitive ?: throw CommandFailedException("value must be a number, boolean or string")
        val known = stateLock.withLock { nodes[nodeId]?.values?.get(id.key) }
            ?: throw CommandFailedException("Node $nodeId has no such value")
        if (!known.writeable) throw CommandFailedException("That value is read-only")
        val fits = when (known.type) {
            "number" -> !value.isString && value.doubleOrNull != null
            "boolean" -> !value.isString && value.booleanOrNull != null
            "string" -> value.isString
            else -> true
        }
        if (!fits) throw CommandFailedException("value does not fit the type ${known.type}")
        write(nodeId, known.id, value)
    }

    /** Admin action `refresh_value`: polls exactly one value (`node.poll_value`). */
    private suspend fun nodePoll(data: JsonObject) {
        val (nodeId, id) = valueRef(data)
        val known = stateLock.withLock { nodes[nodeId]?.values?.get(id.key) }
            ?: throw CommandFailedException("Node $nodeId has no such value")
        if (!known.readable) throw CommandFailedException("That value cannot be read")
        val zc = client ?: throw CommandFailedException("Z-Wave network not connected")
        try {
            zc.request("node.poll_value", mapOf("nodeId" to JsonPrimitive(nodeId), "valueId" to known.id.toJson()))
        } catch (e: ZwaveException) {
            throw CommandFailedException(e.message ?: "poll failed")
        }
    }

    private fun valueRef(data: JsonObject): Pair<Int, ZwaveValueId> {
        val nodeId = data.num("node_id")?.toInt() ?: throw CommandFailedException("node_id is required")
        val cc = data.num("command_class")?.toInt() ?: throw CommandFailedException("command_class is required")
        val endpoint = data.num("endpoint")?.toInt() ?: 0
        val property = data["property"] as? JsonPrimitive ?: throw CommandFailedException("property is required")
        val key = data["property_key"] as? JsonPrimitive
        if (nodeId < 1 || cc < 0 || endpoint < 0) throw CommandFailedException("node_id, command_class and endpoint must be positive numbers")
        return nodeId to ZwaveValueId(cc, endpoint, property, key)
    }

    override suspend fun runAction(action: String, params: JsonObject): JsonObject {
        val zc = client ?: throw CommandFailedException("Z-Wave network not connected")
        var extra: Pair<String, JsonElement>? = null
        try {
            when (action) {
                "start_inclusion" -> {
                    val pin = params.str("dsk_pin")?.also { requirePin(it) }
                    clearInclusion()
                    zc.request("controller.begin_inclusion", ZwaveProtocol.inclusionFields())
                    if (pin != null) rememberPin(pin)
                    extra = "s2" to JsonPrimitive(true)
                }
                "enter_dsk_pin" -> {
                    val pin = params.str("dsk_pin")?.also { requirePin(it) } ?: throw CommandFailedException("dsk_pin is required")
                    val dsk = s2Lock.withLock { awaitingDsk } ?: throw CommandFailedException("No node is waiting for a DSK PIN")
                    submitPin(zc, pin)
                    extra = "dsk" to JsonPrimitive(dsk)
                }
                "stop_inclusion" -> { clearInclusion(); zc.request("controller.stop_inclusion") }
                "start_exclusion" -> zc.request("controller.begin_exclusion", ZwaveProtocol.inclusionFields())
                "stop_exclusion" -> zc.request("controller.stop_exclusion")
                "refresh_node" -> zc.request("node.refresh_info", ZwaveProtocol.nodeFields(params.num("node_id")?.toInt() ?: throw CommandFailedException("node_id is required")))
                "set_value" -> nodeSetValue(params)
                "refresh_value" -> nodePoll(params)
                else -> throw CommandFailedException("Unknown Z-Wave action $action")
            }
        } catch (e: ZwaveException) {
            throw CommandFailedException(e.message ?: "Z-Wave action failed")
        }
        return JsonObject(mapOf("action" to JsonPrimitive(action), "ok" to JsonPrimitive(true)) + listOfNotNull(extra))
    }

    private fun requirePin(pin: String) {
        if (pin.length != 5 || pin.any { it !in '0'..'9' }) throw CommandFailedException("dsk_pin must be the 5 digits printed before the DSK")
    }

    override suspend fun onStop() {
        clearInclusion()
        client = null
    }

    companion object {
        const val CONNECT_TIMEOUT_MS = 10_000L
        const val RESYNC_DEBOUNCE_MS = 250L
        const val REBUILD_DEBOUNCE_MS = 100L
        const val DSK_TIMEOUT_MS = 120_000L

        private val INCLUSION_END_EVENTS = setOf("inclusion stopped", "inclusion failed", "inclusion aborted", "exclusion stopped", "exclusion failed")

        private val STATUS_EVENTS = mapOf("dead" to "dead", "alive" to "alive", "sleep" to "asleep", "wake up" to "awake")
    }
}
