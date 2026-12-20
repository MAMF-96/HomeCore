package com.homecore.server

import com.homecore.server.auth.TokenStore
import com.homecore.smarthome.entity.Context
import com.homecore.smarthome.entity.EntityRuntime
import com.homecore.smarthome.entity.EntityState
import com.homecore.smarthome.entity.ServiceTarget
import kotlinx.serialization.json.JsonObject
import java.util.concurrent.atomic.AtomicInteger

const val SERVER_VERSION = "0.1.0"

/** Global cap on unauthenticated WebSocket sessions. */
const val MAX_PRE_AUTH_SESSIONS = 64

/** Largest accepted first (auth) frame, in bytes. */
const val MAX_AUTH_FRAME_BYTES = 16 * 1024

/** Subscriptions one WebSocket connection may hold. */
const val MAX_SUBSCRIPTIONS_PER_CONNECTION = 100

/** Concurrent `call_service` commands per WebSocket connection. */
const val MAX_CONCURRENT_CALLS_PER_CONNECTION = 8

/** REST request body limit. */
const val MAX_REST_BODY_BYTES = 1024 * 1024

/** Everything the HTTP and WebSocket layers need. The Local Hub owns the entity layer, the server only reads and calls it. */
class ServerContext(
    val entities: EntityRuntime,
    val tokens: TokenStore,
    val locationName: String,
    val version: String = SERVER_VERSION,
) {
    /** WebSocket sessions that connected but have not authenticated yet (capped by [MAX_PRE_AUTH_SESSIONS]). */
    val preAuthSessions = AtomicInteger(0)

    /** All states, in the order the state machine holds them. */
    fun states(): List<EntityState> = entities.states.states.value.values.toList()

    /** Calls `domain.service` on the entity layer. Target keys inside [serviceData] are honoured, as in HA. */
    suspend fun callService(
        domain: String,
        service: String,
        serviceData: JsonObject,
        target: ServiceTarget,
        context: Context,
    ): Result<Unit> = entities.services.call(domain, service, serviceData, target, context)

    /** Entities a service call with this data addresses (after resolving device and area targets). */
    fun resolveTargets(domain: String, serviceData: JsonObject, target: ServiceTarget = ServiceTarget()): List<EntityState> {
        val ids = entities.services.resolve(target + ServiceTarget.fromData(serviceData), domain)
        return ids.mapNotNull { entities.states.get(it) }
    }
}
