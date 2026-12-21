package com.homecore.server.homekit

import com.homecore.server.discovery.LanAddress
import com.homecore.server.storage.writeSecretFile
import com.homecore.smarthome.entity.EntityRuntime
import com.homecore.smarthome.entity.EntityState
import com.homecore.smarthome.entity.EventTypes
import com.homecore.smarthome.entity.ServiceTarget
import com.homecore.smarthome.model.CommandFailedException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory
import java.net.InetAddress
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlinx.serialization.SerializationException
import java.util.Base64
import javax.jmdns.JmDNS
import javax.jmdns.ServiceInfo

private const val MODEL = "HomeCore Bridge"

/** A controller pairing: its long-term public key (hex) and whether it may manage pairings. */
@Serializable
data class HomeKitPairing(val ltpk: String, val admin: Boolean = true)

/**
 * The bridge's persisted state (`homekit.json` in the data directory, mode 0600): the accessory's long-term key pair, the setup
 * code and setup id, the pairings, and which entities are exposed under which accessory id.
 */
@Serializable
data class HomeKitState(
    val enabled: Boolean = false,
    val name: String = "HomeCore",
    val port: Int = HomeKitBridge.DEFAULT_PORT,
    val setupCode: String,
    val setupId: String,
    val deviceId: String,
    val ltsk: String,
    val ltpk: String,
    val exposed: List<String> = emptyList(),
    val aids: Map<String, Int> = emptyMap(),
    val pairings: Map<String, HomeKitPairing> = emptyMap(),
    val configNumber: Int = 1,
    val setupFailures: Int = 0,
)

/**
 * HomeKit Bridge (HAP over IP): exposes the chosen HomeCore entities to Apple Home. Off by default; an admin enables it and picks
 * the entities (`homekit/configure`). Runs in the server JVM only. The setup code is shown to an admin on request
 * (`homekit/show_setup`) and kept in the 0600 state file, never in a log line.
 */
class HomeKitBridge(
    private val file: Path,
    private val entities: EntityRuntime,
    private val scope: CoroutineScope,
    private val mdnsEnabled: Boolean = true,
    private val serverVersion: String = "0.1.0",
) : HapHost {
    private val log = LoggerFactory.getLogger("homecore.server.homekit")
    private val lifecycle = Mutex()
    private val stateLock = Any()
    private val json = Json { prettyPrint = false; ignoreUnknownKeys = true }

    /** Set when the state file could not be read or created: the bridge then stays disabled and never writes the file. */
    @Volatile private var broken: String? = null
    @Volatile private var state: HomeKitState = try {
        load() ?: create()
    } catch (e: Exception) {
        broken = if (e is SerializationException || e is IllegalArgumentException) {
            preserveCorruptFile()
            "The HomeKit state file is corrupt; it was kept as ${file.fileName}.corrupt. Fix or delete it, then restart the server."
        } else {
            "The HomeKit state file cannot be used (${e.javaClass.simpleName})."
        }
        log.error("HomeKit bridge disabled: {}", broken)
        placeholderState()
    }
    @Volatile private var server: HapServer? = null
    @Volatile private var dns: JmDNS? = null
    private val mdnsLock = Any()
    @Volatile private var topology: Topology = Topology.EMPTY
    private val lastValues = HashMap<String, JsonElement?>()
    private var eventJob: Job? = null
    private val pendingEntities = LinkedHashSet<String>()
    private var flushJob: Job? = null

    override val deviceId: String get() = state.deviceId
    override val setupCode: String get() = state.setupCode
    override val setupId: String get() = state.setupId
    override val ltsk: ByteArray get() = HapCrypto.hex(state.ltsk)
    override val ltpk: ByteArray get() = HapCrypto.hex(state.ltpk)

    private val runtimeEntities = object : HapEntities {
        override fun state(entityId: String): EntityState? = entities.states.get(entityId)
        override suspend fun call(domain: String, service: String, data: JsonObject, entityId: String): Result<Unit> =
            entities.services.call(domain, service, data, ServiceTarget.entities(entityId))
    }

    // ------------------------------------------------------------------ lifecycle

    /** Starts the bridge when it is enabled in the state file. Called once at server start. */
    suspend fun startIfEnabled() {
        if (broken == null && state.enabled) lifecycle.withLock { startLocked() }
    }

    suspend fun stop() = lifecycle.withLock { stopLocked() }

    private fun startLocked() {
        if (server != null) return
        rebuildTopology()
        val s = HapServer(this, state.port)
        s.start()
        server = s
        eventJob = scope.launch {
            entities.bus.subscribe(EventTypes.STATE_CHANGED).collect { event ->
                val entityId = (event.data["entity_id"] as? JsonPrimitive)?.content ?: return@collect
                onEntityChanged(entityId)
            }
        }
        updateMdns()
        log.info("HomeKit bridge listening on port {} with {} accessories", s.boundPort, topology.accessoryCount)
    }

    private fun stopLocked() {
        eventJob?.cancel()
        eventJob = null
        flushJob?.cancel()
        flushJob = null
        synchronized(pendingEntities) { pendingEntities.clear() }
        server?.stop()
        server = null
        synchronized(mdnsLock) {
            runCatching { dns?.unregisterAllServices(); dns?.close() }
            dns = null
        }
    }

    // ------------------------------------------------------------------ admin

    /** `homekit/status`: whether the bridge runs and what it exposes. Carries no secrets. */
    suspend fun status(): JsonObject = lifecycle.withLock { statusLocked() }

    private fun statusLocked(): JsonObject = buildJsonObject {
        put("enabled", state.enabled)
        put("running", server != null)
        put("name", state.name)
        put("port", server?.boundPort ?: state.port)
        put("exposed", JsonArray(state.exposed.map { JsonPrimitive(it) }))
        put("paired", state.pairings.size)
        put("setup_failures", state.setupFailures)
        put("config_number", state.configNumber)
        broken?.let { put("error", it) }
    }

    /** `homekit/show_setup`: the setup code and its `X-HM://` setup URI, for an admin to enter or scan. */
    suspend fun showSetup(): JsonObject = lifecycle.withLock {
        buildJsonObject {
            put("setup_code", state.setupCode)
            put("setup_uri", setupUri())
        }
    }

    /**
     * `homekit/configure`: enables or disables the bridge and sets its name, port and exposed entities. Exposed entities must exist
     * and belong to a supported domain. An entity keeps its accessory id across changes.
     */
    suspend fun configure(enabled: Boolean?, name: String?, port: Int?, exposed: List<String>?): JsonObject = lifecycle.withLock {
        val wantExposed = exposed?.distinct()
        if (wantExposed != null) {
            if (wantExposed.size > MAX_EXPOSED) throw CommandFailedException("At most $MAX_EXPOSED entities can be exposed")
            wantExposed.firstOrNull { id -> id.substringBefore('.') !in HapAccessories.SUPPORTED || runtimeEntities.state(id) == null }
                ?.let { throw CommandFailedException("$it cannot be exposed (unknown entity or unsupported domain)") }
        }
        if (port != null && port !in 1024..65535) throw CommandFailedException("port must be between 1024 and 65535")
        if (name != null && (name.isBlank() || name.length > 64)) throw CommandFailedException("name must be 1 to 64 characters")

        requireHealthy()
        val previous = state
        val wasRunning = server != null
        val aids = LinkedHashMap(previous.aids)
        if (wantExposed != null) {
            var next = (aids.values.maxOrNull() ?: 1) + 1
            for (id in wantExposed) if (id !in aids) aids[id] = next++
        }
        val next = previous.copy(
            enabled = enabled ?: previous.enabled,
            name = name ?: previous.name,
            port = port ?: previous.port,
            exposed = wantExposed ?: previous.exposed,
            aids = aids,
            configNumber = if (wantExposed != null || name != null) bumped(previous.configNumber) else previous.configNumber,
        )
        // The new settings are saved only once the bridge has started with them (or was asked to stay off): a port that cannot be
        // bound never leaves `enabled` persisted, and the previous bridge is brought back.
        try {
            state = next
            if (wasRunning) stopLocked()
            if (next.enabled) startLocked()
            synchronized(stateLock) { writeFile(next) }
        } catch (e: Exception) {
            state = previous
            runCatching { stopLocked() }
            if (wasRunning && previous.enabled) runCatching { startLocked() }
            if (e is CommandFailedException) throw e
            log.warn("HomeKit bridge configuration failed: {}", e.javaClass.simpleName)
            throw CommandFailedException("The HomeKit bridge could not start with these settings (is the port free?)")
        }
        statusLocked()
    }

    /** `homekit/reset_pairings`: forgets every controller; the next pairing starts again from the setup code. */
    suspend fun resetPairings(): JsonObject = lifecycle.withLock {
        requireHealthy()
        mutate { it.copy(pairings = emptyMap(), setupFailures = 0, configNumber = bumped(it.configNumber)) }
        server?.closeAll() // no session of a forgotten controller may live on
        updateMdns()
        statusLocked()
    }

    private fun requireHealthy() {
        broken?.let { throw CommandFailedException(it) }
    }

    // ------------------------------------------------------------------ HapHost

    override fun pairings(): Map<String, ByteArray> = state.pairings.mapValues { HapCrypto.hex(it.value.ltpk) }

    override fun addPairing(id: String, ltpk: ByteArray, admin: Boolean) {
        mutate { it.copy(pairings = it.pairings + (id to HomeKitPairing(HapCrypto.toHex(ltpk), admin)), configNumber = bumped(it.configNumber)) }
        updateMdns()
    }

    override fun removePairing(id: String) {
        mutate { it.copy(pairings = it.pairings - id, configNumber = bumped(it.configNumber)) }
        server?.pairingsChanged()
        updateMdns()
    }

    override fun removeAllPairings() {
        mutate { it.copy(pairings = emptyMap(), configNumber = bumped(it.configNumber)) }
        server?.pairingsChanged()
        updateMdns()
    }

    override fun isAdmin(id: String): Boolean = state.pairings[id]?.admin == true

    override fun failedSetupAttempts(): Int = state.setupFailures

    override fun recordFailedSetupAttempt() {
        val failures = mutate { it.copy(setupFailures = it.setupFailures + 1) }.setupFailures
        if (failures >= HapServer.MAX_SETUP_FAILURES) log.warn("HomeKit pair-setup is locked after {} failed attempts; reset the pairings to try again", failures)
    }

    override fun resetSetupFailures() {
        if (state.setupFailures != 0) mutate { it.copy(setupFailures = 0) }
    }

    override fun accessories(): JsonObject = topology.json()

    override fun readCharacteristics(ids: List<Pair<Int, Int>>): JsonArray = JsonArray(ids.map { (aid, iid) ->
        val reader = topology.characteristic(aid, iid)?.read
        buildJsonObject {
            put("aid", aid)
            put("iid", iid)
            if (reader == null) {
                put("status", STATUS_NOT_FOUND)
            } else {
                put("value", reader() ?: JsonNull)
                put("status", 0)
            }
        }
    })

    override fun subscriptionStatus(aid: Int, iid: Int): Int {
        val c = topology.characteristic(aid, iid) ?: return STATUS_NOT_FOUND
        return if (c.notify) 0 else STATUS_NO_NOTIFICATION
    }

    override suspend fun writeCharacteristics(writes: List<HapWrite>): JsonArray {
        val out = ArrayList<JsonElement>()
        for (w in writes) {
            val c = topology.characteristic(w.aid, w.iid)
            val writer = c?.write
            val value = w.value
            val status = when {
                c == null -> STATUS_NOT_FOUND
                value == null -> 0 // event subscription only; the server tracks it
                writer == null -> STATUS_READ_ONLY
                // Fail closed: a value that does not fit the characteristic's format and limits is never passed on.
                !HapValues.valid(c.format, c.props, value) -> STATUS_INVALID_VALUE
                else -> try {
                    withTimeout(WRITE_TIMEOUT_MS) { writer(value) }
                    0
                } catch (e: kotlinx.coroutines.CancellationException) {
                    if (e is kotlinx.coroutines.TimeoutCancellationException) STATUS_WRITE_FAILED else throw e
                } catch (e: Exception) {
                    STATUS_WRITE_FAILED
                }
            }
            out += buildJsonObject { put("aid", w.aid); put("iid", w.iid); put("status", status) }
        }
        return JsonArray(out)
    }

    // ------------------------------------------------------------------ topology and events

    private fun rebuildTopology() {
        val specs = state.exposed.mapNotNull { id ->
            val aid = state.aids[id] ?: return@mapNotNull null
            HapAccessories.spec(id, runtimeEntities)?.let { aid to it }
        }
        topology = buildTopology(state.name, specs, state.deviceId, serverVersion)
        synchronized(lastValues) {
            lastValues.clear()
            lastValues.putAll(topology.values())
        }
    }

    /** Queues [entityId]; a burst of changes is pushed to controllers once, ~[EVENT_DEBOUNCE_MS] later. */
    private fun onEntityChanged(entityId: String) {
        synchronized(pendingEntities) {
            pendingEntities += entityId
            if (flushJob?.isActive != true) {
                flushJob = scope.launch {
                    delay(EVENT_DEBOUNCE_MS)
                    flushChanges()
                }
            }
        }
    }

    /** Pushes the characteristics of the queued entities whose value changed to subscribed controllers. */
    private fun flushChanges() {
        val ids = synchronized(pendingEntities) { pendingEntities.toList().also { pendingEntities.clear() } }
        val changes = HashMap<String, JsonElement?>()
        synchronized(lastValues) {
            for (entityId in ids) for (c in topology.characteristicsOf(entityId)) {
                val value = c.read?.invoke()
                if (lastValues[c.key] != value) {
                    lastValues[c.key] = value
                    changes[c.key] = value
                }
            }
        }
        if (changes.isNotEmpty()) server?.notifyChanged(changes)
    }

    // ------------------------------------------------------------------ mDNS

    private fun updateMdns() {
        if (!mdnsEnabled) return
        synchronized(mdnsLock) { updateMdnsLocked() }
    }

    private fun updateMdnsLocked() {
        val running = server ?: return
        val s = state
        val props = mapOf(
            "c#" to s.configNumber.toString(),
            "ff" to "0",
            "id" to s.deviceId,
            "md" to "HomeCore Bridge",
            "pv" to "1.1",
            "s#" to "1",
            "sf" to if (s.pairings.isEmpty()) "1" else "0",
            "ci" to HapAccessories.CATEGORY_BRIDGE.toString(),
            "sh" to Base64.getEncoder().encodeToString(HapCrypto.sha512((s.setupId + s.deviceId).toByteArray()).copyOf(4)),
        )
        runCatching {
            dns?.unregisterAllServices()
            val address = LanAddress.primaryIpv4()?.let { InetAddress.getByName(it) } ?: InetAddress.getLocalHost()
            val d = dns ?: JmDNS.create(address).also { dns = it }
            d.registerService(ServiceInfo.create("_hap._tcp.local.", s.name.take(63), running.boundPort, 0, 0, props))
        }.onFailure {
            log.warn("HomeKit mDNS advertising failed; pairing by address still works: {}", it.javaClass.simpleName)
        }
    }

    // ------------------------------------------------------------------ state file

    /**
     * The `X-HM://` setup payload: the setup code in bits 0 to 26, the IP transport flag at bit 27, and the category from bit 31,
     * written in base 36 and followed by the setup id. The bit layout is from the HAP spec as recalled and is not checked against
     * a real controller.
     */
    private fun setupUri(): String {
        val value = state.setupCode.replace("-", "").toLong() or (2L shl 27) or (HapAccessories.CATEGORY_BRIDGE.toLong() shl 31)
        return "X-HM://" + base36(value).padStart(9, '0') + state.setupId
    }

    private fun load(): HomeKitState? {
        if (!Files.exists(file)) return null
        val loaded = json.decodeFromString(HomeKitState.serializer(), Files.readString(file))
        require(HapCrypto.hex(loaded.ltsk).size == 32 && HapCrypto.hex(loaded.ltpk).size == 32) { "bad key" }
        require(loaded.deviceId.isNotBlank() && loaded.setupCode.isNotBlank() && loaded.setupId.isNotBlank()) { "missing identity" }
        return loaded
    }

    /** Keeps an unreadable state file as `<name>.corrupt` (0600), so nothing in it is lost to a later fresh start. */
    private fun preserveCorruptFile() {
        runCatching {
            val copy = file.resolveSibling(file.fileName.toString() + ".corrupt")
            Files.copy(file, copy, StandardCopyOption.REPLACE_EXISTING)
            runCatching { Files.setPosixFilePermissions(copy, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")) }
        }
    }

    /** What a bridge with an unusable state file runs on: never enabled, never persisted. */
    private fun placeholderState() = HomeKitState(setupCode = "", setupId = "", deviceId = "", ltsk = "", ltpk = "")

    private fun create(): HomeKitState {
        val (ltsk, ltpk) = HapCrypto.ed25519()
        val created = HomeKitState(
            setupCode = newSetupCode(),
            setupId = newSetupId(),
            deviceId = newDeviceId(),
            ltsk = HapCrypto.toHex(ltsk),
            ltpk = HapCrypto.toHex(ltpk),
        )
        writeFile(created)
        return created
    }

    private fun mutate(change: (HomeKitState) -> HomeKitState): HomeKitState = synchronized(stateLock) {
        requireHealthy()
        val next = change(state)
        writeFile(next)
        state = next
        next
    }

    private fun writeFile(s: HomeKitState) {
        writeSecretFile(file, json.encodeToString(HomeKitState.serializer(), s))
    }

    companion object {
        const val DEFAULT_PORT = 51826
        const val MAX_EXPOSED = 150
        private const val STATUS_NOT_FOUND = -70409 // resource does not exist
        private const val STATUS_WRITE_FAILED = -70402 // communication failure
        private const val STATUS_READ_ONLY = -70404
        private const val STATUS_NO_NOTIFICATION = -70406
        private const val STATUS_INVALID_VALUE = -70410
        private const val WRITE_TIMEOUT_MS = 10_000L
        const val EVENT_DEBOUNCE_MS = 100L

        /** The `c#` configuration number counts 1..65535 and wraps to 1 (HAP section 6.4). */
        internal fun bumped(n: Int): Int = if (n >= 65535 || n < 1) 1 else n + 1

        private val INVALID_CODES = setOf("00000000", "11111111", "22222222", "33333333", "44444444", "55555555", "66666666", "77777777", "88888888", "99999999", "12345678", "87654321")
        private const val ID_ALPHABET = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ"

        internal fun newSetupCode(): String {
            while (true) {
                val raw = HapCrypto.randomBytes(4).fold(0L) { acc, b -> (acc shl 8) or (b.toLong() and 0xff) }
                val code = "%08d".format(raw % 100_000_000L)
                if (code !in INVALID_CODES) return code.substring(0, 3) + "-" + code.substring(3, 5) + "-" + code.substring(5)
            }
        }

        internal fun newSetupId(): String =
            String(HapCrypto.randomBytes(4).map { ID_ALPHABET[(it.toInt() and 0xff) % ID_ALPHABET.length] }.toCharArray())

        internal fun newDeviceId(): String {
            val b = HapCrypto.randomBytes(6)
            b[0] = ((b[0].toInt() and 0xfe) or 0x02).toByte() // locally administered, unicast
            return b.joinToString(":") { "%02X".format(it) }
        }

        internal fun base36(value: Long): String {
            if (value == 0L) return "0"
            val sb = StringBuilder()
            var v = value
            while (v > 0) {
                sb.append(ID_ALPHABET[(v % 36).toInt()])
                v /= 36
            }
            return sb.reverse().toString()
        }
    }
}

/** One characteristic in the accessory topology, served under [aid] and [iid]. */
private class HapChar(
    val aid: Int,
    val iid: Int,
    val format: String,
    val props: Map<String, JsonElement>,
    val notify: Boolean,
    val read: (() -> JsonElement?)?,
    val write: (suspend (JsonElement) -> Unit)?,
) {
    val key: String get() = "$aid.$iid"
}

/**
 * The accessories served to controllers: the bridge (aid 1) and one accessory per exposed entity. Each accessory has an
 * AccessoryInformation service followed by the services from [HapAccessories]; iids count up within an accessory.
 */
private class Topology(
    private val accessories: List<JsonObject>,
    private val chars: Map<Pair<Int, Int>, HapChar>,
    private val byEntity: Map<String, List<HapChar>>,
) {
    /** Bridged accessories, not counting the bridge itself. */
    val accessoryCount: Int get() = accessories.size - 1

    fun json(): JsonObject = buildJsonObject { put("accessories", JsonArray(accessories)) }

    fun characteristic(aid: Int, iid: Int): HapChar? = chars[aid to iid]

    fun characteristicsOf(entityId: String): List<HapChar> = byEntity[entityId].orEmpty()

    fun values(): Map<String, JsonElement?> = chars.values.associate { it.key to it.read?.invoke() }

    companion object {
        val EMPTY = Topology(emptyList(), emptyMap(), emptyMap())
    }
}

private fun buildTopology(name: String, specs: List<Pair<Int, HapAccessorySpec>>, deviceId: String, version: String): Topology {
    val accessories = ArrayList<JsonObject>()
    val chars = HashMap<Pair<Int, Int>, HapChar>()
    val byEntity = HashMap<String, MutableList<HapChar>>()

    fun accessory(aid: Int, entityId: String?, services: List<HapServiceSpec>) {
        var iid = 1
        val serviceJson = ArrayList<JsonElement>()
        for (svc in services) {
            val serviceIid = iid++
            val charJson = ArrayList<JsonElement>()
            for (c in svc.chars) {
                val charIid = iid++
                val hc = HapChar(aid, charIid, c.format, c.props, "ev" in c.perms, c.read, c.write)
                chars[aid to charIid] = hc
                if (entityId != null) byEntity.getOrPut(entityId) { ArrayList() }.add(hc)
                charJson += buildJsonObject {
                    put("type", c.type)
                    put("iid", charIid)
                    put("perms", JsonArray(c.perms.map { JsonPrimitive(it) }))
                    put("format", c.format)
                    for ((k, v) in c.props) put(k, v)
                    c.read?.let { put("value", it() ?: JsonNull) }
                }
            }
            serviceJson += buildJsonObject {
                put("type", svc.type)
                put("iid", serviceIid)
                put("primary", svc.primary)
                put("hidden", false)
                put("characteristics", JsonArray(charJson))
            }
        }
        accessories += buildJsonObject {
            put("aid", aid)
            put("services", JsonArray(serviceJson))
        }
    }

    fun info(accessoryName: String) = HapServiceSpec("3E", listOf(
        HapCharSpec("14", "bool", listOf("pw"), write = { _ -> }), // Identify: accepted, nothing to blink
        HapCharSpec("20", "string", listOf("pr"), read = { JsonPrimitive("HomeCore") }),
        HapCharSpec("21", "string", listOf("pr"), read = { JsonPrimitive(MODEL) }),
        HapCharSpec("23", "string", listOf("pr"), read = { JsonPrimitive(accessoryName) }),
        HapCharSpec("30", "string", listOf("pr"), read = { JsonPrimitive(deviceId) }),
        HapCharSpec("52", "string", listOf("pr"), read = { JsonPrimitive(version) }),
    ))

    accessory(1, null, listOf(info(name)))
    for ((aid, spec) in specs) accessory(aid, spec.entityId, listOf(info(spec.name)) + spec.services)
    return Topology(accessories, chars, byEntity)
}
