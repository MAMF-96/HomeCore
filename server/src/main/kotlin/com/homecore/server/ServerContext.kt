package com.homecore.server

import com.homecore.server.api.WsSessionRegistry
import com.homecore.server.auth.AuthService
import com.homecore.server.auth.PairingService
import com.homecore.server.auth.RateLimiter
import com.homecore.server.auth.SetupCode
import com.homecore.server.auth.TokenStore
import com.homecore.server.discovery.LanAddress
import com.homecore.server.homekit.HomeKitBridge
import com.homecore.server.recorder.Recorder
import com.homecore.smarthome.automation.AutomationSystem
import com.homecore.smarthome.repository.LocalHubRepository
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
    val auth: AuthService,
    val locationName: String,
    val version: String = SERVER_VERSION,
    /** History store; null disables the history commands (they answer `not_supported`). */
    val recorder: Recorder? = null,
    /** The headless Local Hub, for the admin integration commands; null when the server runs without one (tests). */
    val hub: LocalHubRepository? = null,
    /** Automations, scripts, scenes, blueprints and helpers (normally the hub's); null answers `not_supported`. */
    val automation: AutomationSystem? = hub?.automationSystem,
    /** Port advertised in pairing payloads. */
    val port: Int = ServerConfig.DEFAULT_PORT,
    /** Host advertised in pairing payloads (`HOMECORE_PUBLIC_HOST`); null = the LAN address of this machine. */
    val publicHost: String? = null,
    /** Proxies whose `X-Forwarded-For` is believed; see [com.homecore.server.api.ClientAddress]. */
    val trustedProxies: Set<String> = emptySet(),
    /** The onboarding code while no user exists; null once onboarded (or when none was issued). */
    val setupCode: SetupCode? = null,
    /** How often an open WebSocket session re-checks its token (and the user behind it). */
    val sessionRecheckMillis: Long = 60_000,
    /** The HomeKit bridge, driven by the admin HomeKit commands; null when the server runs without one (tests). */
    val homekit: HomeKitBridge? = null,
    /** Dashboards (`lovelace/...` commands); null answers `not_supported`. */
    val dashboards: com.homecore.smarthome.dashboard.DashboardStore? = null,
) {
    /** Owner tokens of M0.3 (`server.tokens.json`); they keep working as the owner. */
    val tokens: TokenStore get() = auth.legacyTokens

    val pairing = PairingService(auth)

    /** Host written into pairing payloads: the configured public host, else this machine's LAN address. Never a Host header. */
    val pairingHost: String by lazy { publicHost ?: LanAddress.primaryIpv4() ?: "localhost" }

    /** Authenticated WebSocket sessions, closed when their token is revoked. */
    val sessions = WsSessionRegistry()

    init {
        auth.addRevocationListener { digests -> sessions.revoke(digests) }
    }

    /** `/auth/token` and onboarding attempts per client address. */
    val loginLimiter = RateLimiter(maxAttempts = 10, windowMillis = 60_000)

    /** `/api/pairing/claim` attempts per client address, plus a global cap on failed claims against distributed guessing. */
    val pairingLimiter = RateLimiter(maxAttempts = 5, windowMillis = 60_000)
    val pairingGlobalLimiter = RateLimiter(maxAttempts = 30, windowMillis = 60_000)

    /** Unauthenticated `/api/webhook/{id}` requests per client address. */
    val webhookLimiter = RateLimiter(maxAttempts = 60, windowMillis = 60_000)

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

    /** As [callService], also returning the service response (`{entity_id: response}`) when the service has one. */
    suspend fun callServiceWithResponse(
        domain: String,
        service: String,
        serviceData: JsonObject,
        target: ServiceTarget,
        context: Context,
    ): Result<JsonObject?> = entities.services.callWithResponse(domain, service, serviceData, target, context)

    /** Entities a service call with this data addresses (after resolving device and area targets). */
    fun resolveTargets(domain: String, serviceData: JsonObject, target: ServiceTarget = ServiceTarget()): List<EntityState> {
        val ids = entities.services.resolve(target + ServiceTarget.fromData(serviceData), domain)
        return ids.mapNotNull { entities.states.get(it) }
    }
}
