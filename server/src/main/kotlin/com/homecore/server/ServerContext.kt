package com.homecore.server

import com.homecore.server.api.WsSessionRegistry
import com.homecore.server.auth.AuthService
import com.homecore.server.auth.Principal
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
    /** Backup and restore; null answers `not_supported`. */
    val backups: com.homecore.server.backup.BackupService? = null,
    /** Long-term statistics (needs the recorder). */
    val statistics: com.homecore.server.recorder.Statistics? = null,
    /** Configured notify targets (e-mail, webhook, ntfy, Telegram). */
    val notifyTargets: com.homecore.server.notify.NotifyService? = null,
    /** The mobile app companion (push over WebSocket, location reports). */
    val mobile: com.homecore.server.notify.MobileService? = null,
    val updates: com.homecore.server.system.UpdateChecker? = null,
    /** This server's identity, proved to apps that challenge it (`/api/identity/challenge`). */
    val identity: com.homecore.server.auth.ServerIdentity = com.homecore.server.auth.ServerIdentity.ephemeral(),
    val repairs: com.homecore.server.system.RepairsRegistry = com.homecore.server.system.RepairsRegistry(null),
    /** Energy dashboard preferences (`energy/...` commands). */
    val energy: com.homecore.server.system.EnergyStore? = null,
    val startedAt: kotlinx.datetime.Instant = kotlinx.datetime.Clock.System.now(),
    /** Called after a restore was staged: the process should exit so its supervisor restarts it (null in tests). */
    val restart: (() -> Unit)? = null,
    /** Declarative plugins (`homecore/plugins/...`); null answers `not_supported`. */
    val plugins: com.homecore.server.plugins.PluginService? = null,
    /** Local media folder and synthesized speech behind signed `/api/media/<token>` URLs; null answers `not_supported`. */
    val media: com.homecore.server.media.MediaService? = null,
    /** Server store for small Phase 5 documents (dismissed suggestions). */
    val store: com.homecore.smarthome.storage.KeyValueStore? = null,
    /** `HOMECORE_ALLOW_COMMAND_LINE=1`: command-line plugins may be installed (off by default). */
    val allowCommandLine: Boolean = false,
) {
    /** Absolute URL a speaker on the LAN can fetch for a server path such as `/api/media/<token>`. */
    fun lanUrl(path: String): String = "http://$pairingHost:$port$path"

    /** Zones, persons and trackers of the hub's automation system (null without one). */
    val presence: com.homecore.smarthome.presence.PresenceSystem? get() = automation?.presence

    /**
     * Location privacy: only admins see where other people are. A user sees their own person and phones in full; for other
     * persons and trackers the state is cut to `home` / `not_home` (never a zone name), coordinates, accuracy and the
     * source are removed, and the timestamps are rounded to the hour (a move is not timed to the second). A zone keeps its
     * place but loses its `persons` list, and its count only includes the persons the user may see.
     */
    fun visibleState(principal: Principal, state: EntityState): EntityState {
        if (principal.isAdmin) return state
        val domain = state.entityId.substringBefore('.')
        if (domain == "zone") return visibleZone(principal, state)
        if (domain != "person" && domain != "device_tracker") return state
        if (state.entityId in presence?.entitiesOwnedBy(principal.userId).orEmpty()) return state
        val coarse = if (state.state == "home" || state.state == "unknown" || state.state == "unavailable") state.state else "not_home"
        return state.copy(
            state = coarse, attributes = JsonObject(state.attributes.filterKeys { it !in LOCATION_ATTRIBUTES }),
            lastChanged = roundTime(state.lastChanged), lastUpdated = roundTime(state.lastUpdated),
            context = state.context.copy(userId = null, parentId = null),
        )
    }

    private fun visibleZone(principal: Principal, zone: EntityState): EntityState {
        val owned = presence?.entitiesOwnedBy(principal.userId).orEmpty()
        val here = (zone.attributes["persons"] as? kotlinx.serialization.json.JsonArray)
            ?.count { ((it as? kotlinx.serialization.json.JsonPrimitive)?.content ?: "") in owned } ?: 0
        return zone.copy(
            state = if (zone.attributes["persons"] == null) zone.state else here.toString(),
            attributes = JsonObject(zone.attributes - "persons"),
            lastChanged = roundTime(zone.lastChanged), lastUpdated = roundTime(zone.lastUpdated),
            context = zone.context.copy(userId = null, parentId = null),
        )
    }

    /** False for the location entities of other people and for zones (their occupancy is person data), for non-admins: history, logbook and events leave them out or show them coarsened. */
    fun canSeeEntity(principal: Principal, entityId: String): Boolean {
        if (principal.isAdmin) return true
        val domain = entityId.substringBefore('.')
        if (domain == "zone") return false
        if (domain != "person" && domain != "device_tracker") return true
        return entityId in presence?.entitiesOwnedBy(principal.userId).orEmpty()
    }

    fun statesFor(principal: Principal): List<EntityState> = states().map { visibleState(principal, it) }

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

    /** Whether [principal] may call `domain.service` through the API (some services, like `notify.*`, are admin-only). */
    fun mayCallService(principal: Principal, domain: String, service: String): Boolean =
        entities.services.mayCall(domain, service, principal.isAdmin, principal.userId)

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

/** Hour resolution: enough for "when did they get home" to stay vague. */
internal fun roundTime(t: kotlinx.datetime.Instant): kotlinx.datetime.Instant = kotlinx.datetime.Instant.fromEpochSeconds(t.epochSeconds / 3600 * 3600)

/** Attributes that reveal where somebody is. */
private val LOCATION_ATTRIBUTES = setOf("latitude", "longitude", "gps_accuracy", "source", "altitude", "battery_level", "vertical_accuracy", "speed", "course")
