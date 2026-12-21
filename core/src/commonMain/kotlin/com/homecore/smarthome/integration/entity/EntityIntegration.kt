package com.homecore.smarthome.integration.entity

import com.homecore.smarthome.debug.DebugLogger
import com.homecore.smarthome.debug.LogChannel
import com.homecore.smarthome.debug.LogDirection
import com.homecore.smarthome.entity.EntityEntry
import com.homecore.smarthome.entity.DeviceEntry
import com.homecore.smarthome.entity.EntityRuntime
import com.homecore.smarthome.entity.EntityServiceHandler
import com.homecore.smarthome.entity.EntityState
import com.homecore.smarthome.entity.EntityToSmartDevice
import com.homecore.smarthome.entity.LegacyIntegrationBridge
import com.homecore.smarthome.entity.LegacyKeys
import com.homecore.smarthome.entity.ServiceTarget
import com.homecore.smarthome.entity.StateUpdate
import com.homecore.smarthome.entity.States
import com.homecore.smarthome.entity.slugify
import com.homecore.smarthome.integration.Integration
import com.homecore.smarthome.integration.deviceId
import com.homecore.smarthome.model.CommandFailedException
import com.homecore.smarthome.model.DeviceCommand
import com.homecore.smarthome.model.IntegrationConfig
import com.homecore.smarthome.model.IntegrationHealth
import com.homecore.smarthome.model.RepositorySource
import com.homecore.smarthome.model.SmartDevice
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** One entity an entity-native integration publishes. [key] is stable within its device (`main`, `motion`, `temperature`...). */
data class EntitySpec(
    val key: String,
    val domain: String,
    val state: String,
    val attributes: JsonObject = JsonObject(emptyMap()),
    /** Appended to the device name for the entity name and its suggested entity id. */
    val nameSuffix: String? = null,
    val deviceClass: String? = null,
    val unit: String? = null,
    val icon: String? = null,
)

/**
 * A device and its entities. [localId] is unique within the integration; the registry device id is
 * `"<integration id>:<localId>"`, like the legacy devices, so overrides and the app's rooms keep working.
 */
data class DeviceSpec(
    val localId: String,
    val name: String,
    val entities: List<EntitySpec>,
    val manufacturer: String? = null,
    val model: String? = null,
    val swVersion: String? = null,
    val suggestedArea: String? = null,
    val address: String? = null,
    /** `LIGHT`, `SENSOR`... when the app's device cards can show it; null = [LegacyKeys.NO_LEGACY] (media players, weather, calendars). */
    val legacyType: String? = null,
)

/**
 * Publishes an integration's devices / entities into an [EntityRuntime] and keeps the legacy [SmartDevice] view
 * of the ones the app's cards understand. Without a shared runtime (the Local Hub without the entity layer) it
 * runs on a private in-memory one, so the same code path serves both.
 */
class EntityPublisher(private val config: IntegrationConfig) {
    var runtime: EntityRuntime = EntityRuntime()
        private set
    private var shared = false

    private val _devices = MutableStateFlow<List<SmartDevice>>(emptyList())
    /** Legacy view (lights, sensors...) for the app's cards and the integration status. */
    val devices: StateFlow<List<SmartDevice>> = _devices.asStateFlow()

    private val owned = MutableStateFlow<Set<String>>(emptySet())
    private val unregister = ArrayList<() -> Unit>()

    /** Entity ids this integration currently owns. */
    val ownedEntities: Set<String> get() = owned.value

    fun attach(shared: EntityRuntime) {
        runtime = shared
        this.shared = true
    }

    fun owns(entityId: String): Boolean = entityId in owned.value

    /** The entity registered for [localId] / [key], if any. */
    fun entityIdOf(localId: String, key: String): String? =
        runtime.registries.entityByUniqueId(config.id, uniqueId(localId, key))?.entityId

    /** `(localId, key)` an owned entity id was registered for. */
    fun refOf(entityId: String): Pair<String, String>? {
        val e = runtime.registries.entity(entityId) ?: return null
        if (e.platform != config.id) return null
        val u = e.uniqueId.removePrefix("${config.id}:")
        return u.substringBeforeLast('#') to u.substringAfterLast('#')
    }

    private fun uniqueId(localId: String, key: String) = LegacyIntegrationBridge.uniqueIdOf(config.deviceId(localId), key)

    /** Replaces everything this integration published with [specs]: devices, entities and states, in one atomic swap. */
    fun sync(specs: List<DeviceSpec>) {
        val reg = runtime.registries
        val updates = ArrayList<StateUpdate>()
        val seen = LinkedHashSet<String>()
        val legacyEntries = LinkedHashMap<String, EntityEntry>()
        val legacyDevices = LinkedHashMap<String, DeviceEntry>()
        for (d in specs) {
            val deviceId = config.deviceId(d.localId)
            val device = reg.upsertDevice(
                (reg.device(deviceId) ?: DeviceEntry(id = deviceId, name = d.name)).copy(
                    integrationId = config.id, name = d.name, manufacturer = d.manufacturer, model = d.model, swVersion = d.swVersion,
                    suggestedArea = d.suggestedArea, address = d.address, protocol = "LAN",
                    legacyType = d.legacyType ?: LegacyKeys.NO_LEGACY,
                )
            )
            legacyDevices[deviceId] = device
            for (e in d.entities) {
                val objectId = slugify(d.name).ifEmpty { slugify(d.localId) } + (e.nameSuffix?.let { "_" + slugify(it) } ?: "")
                val entry = reg.getOrCreateEntity(e.domain, config.id, uniqueId(d.localId, e.key), objectId) {
                    it.copy(
                        deviceId = deviceId, translationKey = e.key,
                        originalName = e.nameSuffix?.let { s -> "${d.name} $s" } ?: d.name,
                        deviceClass = e.deviceClass, unitOfMeasurement = e.unit, icon = e.icon,
                    )
                }
                seen += entry.entityId
                legacyEntries[entry.entityId] = entry
                updates += StateUpdate(entry.entityId, e.state, withFriendlyName(e.attributes, entry.originalName ?: d.name))
            }
        }
        val gone = owned.value - seen
        owned.value = seen
        runtime.states.setAll(updates, gone)
        val stateMap = LinkedHashMap<String, EntityState>()
        for (id in seen) runtime.states[id]?.let { stateMap[id] = it }
        _devices.value = EntityToSmartDevice.project(stateMap, legacyEntries, legacyDevices)
    }

    /** Marks every owned entity unavailable (connection lost) without forgetting it. */
    fun markUnavailable() {
        val updates = owned.value.mapNotNull { id -> runtime.states[id]?.takeIf { it.state != States.UNAVAILABLE }?.let { StateUpdate(id, States.UNAVAILABLE, it.attributes) } }
        runtime.states.setAll(updates)
        _devices.value = _devices.value.map { it.copy(isOnline = false) }
    }

    /** Registers `domain.service` for the entities this integration owns. Unregistered by [release]. */
    fun service(domain: String, service: String, handler: EntityServiceHandler) {
        unregister += runtime.services.registerScoped(domain, service, ::owns, handler)
    }

    /** Removes the services and states (the registry entries stay, so entity ids survive a restart). */
    fun release() {
        unregister.forEach { runCatching(it) }
        unregister.clear()
        val ids = owned.value
        owned.value = emptySet()
        runtime.states.setAll(emptyList(), ids)
        _devices.value = emptyList()
    }

    private fun withFriendlyName(attrs: JsonObject, name: String): JsonObject =
        if ("friendly_name" in attrs) attrs else JsonObject(attrs + ("friendly_name" to JsonPrimitive(name)))
}

/**
 * Base class of the native (entity-first) integrations: Hue, Cast, Sonos, weather, calendar. They publish
 * [DeviceSpec]s through [publisher] and register services on it; the hub attaches the shared [EntityRuntime]
 * with [attach] before [start]. [devices] / [send] keep them usable from the legacy `SmartDevice` path.
 */
abstract class EntityIntegration(
    final override val config: IntegrationConfig,
    protected val logger: DebugLogger,
) : Integration {
    protected val publisher = EntityPublisher(config)
    protected val _health = MutableStateFlow<IntegrationHealth>(IntegrationHealth.Stopped)
    override val health: StateFlow<IntegrationHealth> = _health.asStateFlow()
    override val devices: StateFlow<List<SmartDevice>> get() = publisher.devices

    private var job: Job? = null

    /** Shares the hub's entity layer; call before [start]. */
    fun attach(runtime: EntityRuntime) = publisher.attach(runtime)

    /** The private or shared runtime the integration publishes into (tests read states from it). */
    val runtime: EntityRuntime get() = publisher.runtime

    /** Registers the integration's services (called once from [start]). */
    protected abstract fun registerServices()

    /** The integration's main loop (connect, poll, listen). It runs until cancelled; a throw marks the integration failed. */
    protected abstract suspend fun CoroutineScope.run()

    protected open suspend fun onStop() {}

    override fun start(scope: CoroutineScope) {
        job?.cancel()
        _health.value = IntegrationHealth.Connecting
        registerServices()
        job = scope.launch {
            try {
                run()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                _health.value = IntegrationHealth.Failed(safeMessage(e))
                publisher.markUnavailable()
            }
        }
    }

    override suspend fun stop() {
        job?.cancel()
        job = null
        runCatching { onStop() }
        publisher.release()
        _health.value = IntegrationHealth.Stopped
    }

    override suspend fun ping(): Result<Long> = Result.success(0L)

    override suspend fun send(device: SmartDevice, command: DeviceCommand): Result<Unit> = runCatching {
        val (domain, service, data) = LegacyIntegrationBridge.serviceCallFor(device, command) ?: return@runCatching
        val entity = publisher.entityIdOf(device.id.substringAfter(':'), LegacyKeys.MAIN) ?: throw CommandFailedException("${device.name} has no entity")
        publisher.runtime.services.call(domain, service, data, ServiceTarget.entities(entity)).getOrThrow()
    }

    protected fun log(msg: String, payload: String? = null) =
        logger.log(LogChannel.HTTP, LogDirection.INFO, msg, payload, RepositorySource.LIVE)

    /** An error message that never carries secrets (URLs with userinfo, keys). */
    protected fun safeMessage(e: Throwable): String = redactSecrets(e.message ?: e::class.simpleName ?: "error", config)
}

private val URL_USERINFO = Regex("(?i)(https?|rtsp|wss?|webcals?|caldavs?)://[^/\\s@]*@")

/** Query parameters that carry credentials or signatures (matched by exact name). */
private val QUERY_SECRET = Regex(
    "(?i)([?&;](?:pwd|pass|passwd|password|psw|token|access_token|id_token|refresh_token|key|apikey|api_key|auth|authsig|sig|signature|secret|" +
        "x-amz-signature|x-amz-credential|x-amz-security-token|x-goog-signature|x-goog-credential|user|usr|username)=)[^&#\\s]*",
)

/** Google private iCal feeds keep their secret in the path: `/private-<token>/basic.ics`. */
private val PRIVATE_PATH = Regex("(?i)/private-[^/\\s?#]+")

/** Alarm, lock and PIN codes as JSON (`"code": "1234"`) or in a form / query (`pin=1234`). Plain words such as "error code 404" are kept. */
private val CODE_SECRET = Regex("""(?i)("(?:code|pin|passcode|alarm_code)"\s*:\s*"|(?<![A-Za-z])(?:passcode|alarm_code|pin)=)[^"&\s]*""")

/**
 * Strips this config's secrets (and the `webcal://` -> `https://` rewritten forms of them), `user:pass@` URL userinfo, credential
 * query parameters and Google `private-*` path tokens from [text] (logs, health messages).
 */
fun redactSecrets(text: String, config: IntegrationConfig? = null): String {
    var out = text
    if (config != null) {
        val secrets = ArrayList<String>()
        secrets += config.password
        for (v in config.options.filterKeys { it in com.homecore.smarthome.model.SECRET_OPTION_KEYS }.values) {
            secrets += v
            val lower = v.lowercase()
            for (scheme in listOf("webcals://" to "https://", "webcal://" to "https://", "caldavs://" to "https://", "caldav://" to "http://")) {
                if (lower.startsWith(scheme.first)) { val rest = v.substring(scheme.first.length); secrets += scheme.second + rest; if (scheme.first == "webcal://") secrets += "http://$rest" }
            }
        }
        for (sec in secrets.sortedByDescending { it.length }) if (sec.length >= 4) out = out.replace(sec, "***")
    }
    out = URL_USERINFO.replace(out) { it.groupValues[1] + "://" }
    out = QUERY_SECRET.replace(out) { it.groupValues[1] + "***" }
    out = CODE_SECRET.replace(out) { it.groupValues[1] + "***" }
    return PRIVATE_PATH.replace(out, "/private-***")
}

/** [url] without its query string and fragment (attributes shown in the UI must not carry signed-URL tokens). */
fun stripUrlQuery(url: String): String = SIGNED_MEDIA_PATH.replace(redactSecrets(url.substringBefore('#').substringBefore('?'))) { "/api/media/***" }

/** A signed, short-lived media link (`/api/media/<token>`): the token is a credential, so it never goes into a state attribute. */
private val SIGNED_MEDIA_PATH = Regex("/api/media/[^\\s/?#]+")
