package com.homecore.smarthome.entity

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** What a service call acts on (Home Assistant `target`). Empty = nothing (or the whole domain for entity-less services). */
data class ServiceTarget(
    val entityIds: Set<String> = emptySet(),
    val deviceIds: Set<String> = emptySet(),
    val areaIds: Set<String> = emptySet(),
) {
    val isEmpty: Boolean get() = entityIds.isEmpty() && deviceIds.isEmpty() && areaIds.isEmpty()

    operator fun plus(o: ServiceTarget) = ServiceTarget(entityIds + o.entityIds, deviceIds + o.deviceIds, areaIds + o.areaIds)

    companion object {
        fun entities(vararg ids: String) = ServiceTarget(entityIds = ids.toSet())

        /** Reads `entity_id` / `device_id` / `area_id` (string or list) from service data, as HA allows. */
        fun fromData(data: JsonObject): ServiceTarget =
            ServiceTarget(ids(data["entity_id"]), ids(data["device_id"]), ids(data["area_id"]))

        private fun ids(e: JsonElement?): Set<String> = when (e) {
            is JsonArray -> e.mapNotNull { (it as? JsonPrimitive)?.content }.toSet()
            is JsonPrimitive -> e.content.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
            else -> emptySet()
        }
    }
}

/** A resolved call handed to a [ServiceHandler]: [entityIds] are the target entities of the service's domain. */
data class ServiceCall(
    val domain: String,
    val service: String,
    /** Service data without the target keys. */
    val data: JsonObject,
    val target: ServiceTarget,
    val entityIds: List<String>,
    val context: Context,
)

fun interface ServiceHandler {
    suspend fun handle(call: ServiceCall)
}

/**
 * A handler for the entities one integration owns. It may answer with data (HA "service responses", e.g.
 * `weather.get_forecasts`, `calendar.get_events`): the registry files each answer under its entity id.
 */
fun interface EntityServiceHandler {
    /** Entities the handler acts on are `call.entityIds` (already limited to the ones it owns). Returns the response per entity id, or null. */
    suspend fun handle(call: ServiceCall): Map<String, JsonElement>?
}

class ServiceNotFoundException(domain: String, service: String) : Exception("Service $domain.$service not found")

/**
 * `domain.service` → handler. [call] resolves the target (entities, devices, areas; an entity's own area
 * overrides its device's) to the entities of the service's domain that exist in the [StateMachine],
 * fires `call_service` and runs the handler.
 */
class ServiceRegistry(
    private val bus: EventBus,
    private val states: StateMachine,
    private val registries: Registries,
) {
    private val handlers = MutableStateFlow<Map<String, ServiceHandler>>(emptyMap())
    private val _services = MutableStateFlow<Map<String, Set<String>>>(emptyMap())

    private class Scoped(val owns: (String) -> Boolean, val handler: EntityServiceHandler)
    private val scoped = MutableStateFlow<Map<String, List<Scoped>>>(emptyMap())

    /** domain → service names. */
    val services: StateFlow<Map<String, Set<String>>> = _services.asStateFlow()

    fun register(domain: String, service: String, handler: ServiceHandler) {
        handlers.update { it + ("$domain.$service" to handler) }
        _services.update { it + (domain to ((it[domain] ?: emptySet()) + service)) }
    }

    /**
     * Registers `domain.service` for the entities [owns] says are yours, next to other owners of the same service
     * (the legacy bridge, other integrations). A call is split by entity: each owner gets its own entities.
     * Returns a function that removes this registration (call it when the integration unloads).
     */
    fun registerScoped(domain: String, service: String, owns: (String) -> Boolean, handler: EntityServiceHandler): () -> Unit {
        val key = "$domain.$service"
        val entry = Scoped(owns, handler)
        scoped.update { it + (key to (it[key].orEmpty() + entry)) }
        _services.update { it + (domain to ((it[domain] ?: emptySet()) + service)) }
        return {
            scoped.update { m -> (m[key].orEmpty() - entry).let { left -> if (left.isEmpty()) m - key else m + (key to left) } }
            if (!has(domain, service)) _services.update { m ->
                val left = (m[domain] ?: emptySet()) - service
                if (left.isEmpty()) m - domain else m + (domain to left)
            }
        }
    }

    /** `domain.service` → the one non-admin user who may still call it (null: admins only). Enforced by the server's API layer ([mayCall]). */
    private val restricted = MutableStateFlow<Map<String, String?>>(emptyMap())

    /** Marks `domain.service` as admin-only for API callers; [exceptUserId] may call it too (their own phone). Automations are not affected. */
    fun restrictToAdmins(domain: String, service: String, exceptUserId: String? = null) {
        restricted.update { it + ("$domain.$service" to exceptUserId) }
    }

    /** Whether an API caller ([isAdmin] / [userId]) may call `domain.service`. */
    fun mayCall(domain: String, service: String, isAdmin: Boolean, userId: String?): Boolean {
        if (isAdmin) return true
        val key = "$domain.$service"
        val map = restricted.value
        if (key !in map) return true
        val owner = map[key]
        return owner != null && owner == userId
    }

    /** Lifts an admin-only restriction set by [restrictToAdmins]. */
    fun unrestrict(domain: String, service: String) {
        restricted.update { it - "$domain.$service" }
    }

    fun unregister(domain: String, service: String) {
        restricted.update { it - "$domain.$service" }
        handlers.update { it - "$domain.$service" }
        _services.update { m ->
            val left = (m[domain] ?: emptySet()) - service
            if (left.isEmpty()) m - domain else m + (domain to left)
        }
    }

    fun has(domain: String, service: String): Boolean = "$domain.$service" in handlers.value || "$domain.$service" in scoped.value

    /** Entity ids of [domain] (all domains when null) that [target] points at, in state-machine order. */
    fun resolve(target: ServiceTarget, domain: String? = null): List<String> {
        val known = states.states.value.keys
        val entries = registries.entities.value
        val devices = registries.devices.value
        val picked = LinkedHashSet<String>()
        target.entityIds.filter { it in known }.forEach { picked += it }
        if (target.deviceIds.isNotEmpty() || target.areaIds.isNotEmpty()) {
            for (id in known) {
                val e = entries[id] ?: continue
                if (e.deviceId != null && e.deviceId in target.deviceIds) { picked += id; continue }
                val area = e.areaId ?: e.deviceId?.let { devices[it]?.areaId }
                if (area != null && area in target.areaIds) picked += id
            }
        }
        return if (domain == null) picked.toList() else picked.filter { it.substringBefore('.') == domain }
    }

    /**
     * Calls `domain.service`. Target keys in [data] (`entity_id`, `device_id`, `area_id`) are merged into [target].
     * Failure: unknown service, or what the handler threw.
     */
    suspend fun call(
        domain: String,
        service: String,
        data: JsonObject = JsonObject(emptyMap()),
        target: ServiceTarget = ServiceTarget(),
        context: Context = Context(),
    ): Result<Unit> = callWithResponse(domain, service, data, target, context).map { }

    /**
     * Like [call], and returns the response of services that have one (`{entity_id: response}`), or null.
     * Used for `return_response` over the WebSocket and `response_variable` in automations.
     */
    suspend fun callWithResponse(
        domain: String,
        service: String,
        data: JsonObject = JsonObject(emptyMap()),
        target: ServiceTarget = ServiceTarget(),
        context: Context = Context(),
    ): Result<JsonObject?> {
        val key = "$domain.$service"
        val default = handlers.value[key]
        val owners = scoped.value[key].orEmpty()
        if (default == null && owners.isEmpty()) return Result.failure(ServiceNotFoundException(domain, service))
        val fullTarget = target + ServiceTarget.fromData(data)
        val cleanData = JsonObject(data.filterKeys { it !in TARGET_KEYS })
        bus.fire(
            EventTypes.CALL_SERVICE,
            buildJsonObject {
                put("domain", domain)
                put("service", service)
                // Alarm, lock and PIN codes never reach the bus (logbook, recorder, subscribers).
                put("service_data", JsonObject(cleanData.filterKeys { it !in SECRET_DATA_KEYS }))
            },
            context,
        )
        val call = ServiceCall(domain, service, cleanData, fullTarget, resolve(fullTarget, domain), context)
        return try {
            var remaining = call.entityIds
            var matched = false
            var firstError: Exception? = null
            val responses = LinkedHashMap<String, JsonElement>()
            for (owner in owners) {
                val mine = remaining.filter(owner.owns)
                if (mine.isEmpty()) continue
                remaining = remaining - mine.toSet()
                matched = true
                try {
                    owner.handler.handle(call.copy(entityIds = mine))?.let { responses.putAll(it) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (firstError == null) firstError = e
                }
            }
            if (default != null && (remaining.isNotEmpty() || !matched)) {
                try {
                    default.handle(call.copy(entityIds = remaining))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (firstError == null) firstError = e
                }
            } else if (default == null && !matched) {
                firstError = IllegalStateException("$key: no matching entities")
            }
            firstError?.let { throw it }
            Result.success(if (responses.isEmpty()) null else JsonObject(responses))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    companion object {
        val TARGET_KEYS = setOf("entity_id", "device_id", "area_id")

        /** Service data keys that carry a code; kept off the bus and out of traces. */
        val SECRET_DATA_KEYS = setOf("code", "pin", "passcode", "alarm_code")

        /** [data] without its code keys, for logs, traces and events. */
        fun withoutSecrets(data: JsonObject): JsonObject = JsonObject(data.filterKeys { it !in SECRET_DATA_KEYS })
    }
}
