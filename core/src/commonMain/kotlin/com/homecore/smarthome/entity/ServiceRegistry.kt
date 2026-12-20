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

    /** domain → service names. */
    val services: StateFlow<Map<String, Set<String>>> = _services.asStateFlow()

    fun register(domain: String, service: String, handler: ServiceHandler) {
        handlers.update { it + ("$domain.$service" to handler) }
        _services.update { it + (domain to ((it[domain] ?: emptySet()) + service)) }
    }

    fun unregister(domain: String, service: String) {
        handlers.update { it - "$domain.$service" }
        _services.update { m ->
            val left = (m[domain] ?: emptySet()) - service
            if (left.isEmpty()) m - domain else m + (domain to left)
        }
    }

    fun has(domain: String, service: String): Boolean = "$domain.$service" in handlers.value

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
    ): Result<Unit> {
        val handler = handlers.value["$domain.$service"] ?: return Result.failure(ServiceNotFoundException(domain, service))
        val fullTarget = target + ServiceTarget.fromData(data)
        val cleanData = JsonObject(data.filterKeys { it !in TARGET_KEYS })
        bus.fire(
            EventTypes.CALL_SERVICE,
            buildJsonObject {
                put("domain", domain)
                put("service", service)
                put("service_data", cleanData)
            },
            context,
        )
        val call = ServiceCall(domain, service, cleanData, fullTarget, resolve(fullTarget, domain), context)
        return try {
            handler.handle(call)
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private companion object {
        val TARGET_KEYS = setOf("entity_id", "device_id", "area_id")
    }
}
