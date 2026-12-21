package com.homecore.server.api

import com.homecore.server.ServerContext
import com.homecore.server.auth.Principal
import com.homecore.smarthome.dashboard.DashboardException
import com.homecore.smarthome.dashboard.DashboardInfo
import com.homecore.smarthome.dashboard.DashboardStore
import com.homecore.smarthome.dashboard.Lovelace
import com.homecore.smarthome.entity.StateMachine
import com.homecore.smarthome.yaml.YamlException
import io.ktor.server.websocket.DefaultWebSocketServerSession
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Dashboards (HA `lovelace` commands) plus the Developer Tools commands `fire_event` and `homecore/states/set`.
 *
 * Every user lists and reads the dashboards visible to them (shared ones, admin-only ones for admins, and their own
 * personal ones). Writing a shared dashboard (create, update, delete, config save/delete, and the default dashboard)
 * needs an admin; a personal dashboard (`personal: true` on create, owned through `user_id`) may be written by its
 * owner. `fire_event` and `homecore/states/set` are admin only.
 */
object LovelaceApi {
    val COMMANDS = setOf(
        "lovelace/dashboards/list", "lovelace/dashboards/create", "lovelace/dashboards/update", "lovelace/dashboards/delete",
        "lovelace/config", "lovelace/config/save", "lovelace/config/delete",
        "fire_event", "homecore/states/set",
    )

    /** Personal dashboards one user may own. */
    const val MAX_PERSONAL = 20

    /** All personal configs of one user together (UTF-8 bytes of their JSON). */
    const val MAX_PERSONAL_BYTES = 5_000_000
    /** One config as sent (its YAML text or its JSON), checked before it is parsed. */
    const val MAX_CONFIG_BYTES = 1_000_000

    private const val SUFFIX_CHARS = "abcdefghijklmnopqrstuvwxyz0123456789"

    private val json = Json { encodeDefaults = true }

    fun handles(type: String) = type in COMMANDS

    fun info(d: DashboardInfo): JsonElement = json.encodeToJsonElement(DashboardInfo.serializer(), d)

    /** Runs one command for [principal]; throws [ApiError] / [DashboardException]. */
    suspend fun run(ctx: ServerContext, store: DashboardStore, principal: Principal, type: String, m: JsonObject): JsonElement {
        fun requireAdmin() { if (!principal.isAdmin) throw ApiError("unauthorized", "Admin access required") }
        fun visible(d: DashboardInfo): DashboardInfo? =
            d.takeIf { (it.userId == null || it.userId == principal.userId) && (!it.requireAdmin || principal.isAdmin) }
        /** Shared dashboards need an admin; personal ones their owner. Returns the dashboard (null = default). */
        fun writable(urlPath: String?): DashboardInfo? {
            if (urlPath == null || urlPath == DashboardStore.DEFAULT_URL_PATH) { requireAdmin(); return null }
            val d = store.get(urlPath) ?: throw ApiError("not_found", "Dashboard not found")
            visible(d) ?: throw ApiError("not_found", "Dashboard not found")
            if (d.userId == null) requireAdmin() else if (d.userId != principal.userId) throw ApiError("unauthorized", "Not your dashboard")
            return d
        }
        return when (type) {
            "lovelace/dashboards/list" -> JsonArray(store.visibleTo(principal.userId, principal.isAdmin).map(::info))
            "lovelace/dashboards/create" -> {
                val personal = m.flag("personal") ?: false
                if (!personal) requireAdmin()
                if (personal && store.list().count { it.userId == principal.userId } >= MAX_PERSONAL) {
                    throw ApiError("invalid_format", "At most $MAX_PERSONAL personal dashboards")
                }
                val requested = m.req("url_path")
                // Personal dashboards are stored under a unique url_path: the stored path and its config key are global, so
                // two users asking for the same path must not share (or reveal) each other's dashboard.
                val urlPath = if (personal) {
                    DashboardStore.checkUrlPath(requested)
                    if (requested.length > 50) throw ApiError("invalid_format", "url_path is at most 50 characters for a personal dashboard")
                    "$requested-" + (1..8).map { SUFFIX_CHARS.random() }.joinToString("")
                } else requested
                info(store.create(
                    urlPath = urlPath, title = m.req("title"), icon = m.text("icon"),
                    showInSidebar = m.flag("show_in_sidebar") ?: true,
                    requireAdmin = if (personal) false else m.flag("require_admin") ?: false,
                    userId = if (personal) principal.userId else null,
                ))
            }
            "lovelace/dashboards/update" -> {
                val d = store.byId(m.req("dashboard_id"))?.let { visible(it) } ?: throw ApiError("not_found", "Dashboard not found")
                writable(d.urlPath)
                val patch = JsonObject(m - setOf("id", "type", "dashboard_id") - (if (d.userId != null) setOf("require_admin") else emptySet()))
                info(store.update(d.id, patch))
            }
            "lovelace/dashboards/delete" -> {
                val d = store.byId(m.req("dashboard_id"))?.let { visible(it) } ?: throw ApiError("not_found", "Dashboard not found")
                writable(d.urlPath)
                store.delete(d.id)
                JsonNull
            }
            "lovelace/config" -> {
                val path = m.text("url_path")?.takeIf { it != DashboardStore.DEFAULT_URL_PATH }
                if (path != null) store.get(path)?.let { visible(it) } ?: throw ApiError("config_not_found", "No config found (dashboard not found)")
                store.rawConfig(path) ?: throw ApiError("config_not_found", "No config found.")
            }
            "lovelace/config/save" -> {
                val path = m.text("url_path")?.takeIf { it != DashboardStore.DEFAULT_URL_PATH }
                val owned = writable(path)
                // Size first: an oversized config is refused before anything is parsed.
                val raw = m["config"]
                val bytes = when (raw) {
                    is JsonPrimitive -> raw.content.encodeToByteArray().size
                    is JsonObject -> raw.toString().encodeToByteArray().size
                    else -> 0
                }
                if (bytes > MAX_CONFIG_BYTES) throw ApiError("invalid_format", "config is too large")
                if (owned?.userId != null) {
                    val others = store.list().filter { it.userId == principal.userId && it.urlPath != path }
                        .sumOf { store.rawConfig(it.urlPath)?.toString()?.encodeToByteArray()?.size ?: 0 }
                    if (others + bytes > MAX_PERSONAL_BYTES) throw ApiError("invalid_format", "Personal dashboards may use at most 5 MB in total")
                }
                val cfg = when (val c = m["config"]) {
                    is JsonObject -> Lovelace.parse(c).config
                    is JsonPrimitive -> if (c.isString) Lovelace.fromYaml(c.content).config else throw ApiError("invalid_format", "config must be an object or YAML text")
                    else -> throw ApiError("invalid_format", "config is required")
                }
                store.saveConfig(path, cfg)
                JsonNull
            }
            "lovelace/config/delete" -> {
                val path = m.text("url_path")?.takeIf { it != DashboardStore.DEFAULT_URL_PATH }
                writable(path)
                store.deleteConfig(path)
                JsonNull
            }
            "fire_event" -> {
                requireAdmin()
                val eventType = m.req("event_type")
                if (eventType.length > 64 || !Regex("^[a-zA-Z0-9_.:-]+$").matches(eventType)) throw ApiError("invalid_format", "Invalid event_type")
                val data = m["event_data"] as? JsonObject ?: JsonObject(emptyMap())
                val ev = ctx.entities.bus.fire(eventType, data)
                buildJsonObject { put("context", buildJsonObject { put("id", ev.context.id) }) }
            }
            "homecore/states/set" -> {
                requireAdmin()
                val entityId = m.req("entity_id")
                if (!StateMachine.isValidEntityId(entityId)) throw ApiError("invalid_format", "Invalid entity_id")
                val state = m.text("state") ?: throw ApiError("invalid_format", "state is required")
                if (state.length > 255) throw ApiError("invalid_format", "state is longer than 255 characters")
                val attrs = m["attributes"] as? JsonObject ?: ctx.entities.states[entityId]?.attributes ?: JsonObject(emptyMap())
                val s = ctx.entities.states.set(entityId, state, attrs, forceUpdate = true)
                buildJsonObject { put("entity_id", s.entityId); put("state", s.state) }
            }
            else -> throw ApiError("unknown_command", "Unknown command")
        }
    }

    private fun JsonObject.text(k: String) = (this[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
    private fun JsonObject.req(k: String) = text(k)?.takeIf { it.isNotBlank() } ?: throw ApiError("invalid_format", "$k is required")
    private fun JsonObject.flag(k: String) = (this[k] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull
}

/** WebSocket side of [LovelaceApi]; false when [type] is not one of its commands. */
internal suspend fun DefaultWebSocketServerSession.handleLovelaceCommand(
    ctx: ServerContext,
    principal: Principal,
    id: Long,
    type: String,
    message: JsonObject,
): Boolean {
    if (!LovelaceApi.handles(type)) return false
    val store = ctx.dashboards
    if (store == null && type.startsWith("lovelace/")) {
        reply(WsMessages.error(id, "not_supported", "Dashboards are not available on this server"))
        return true
    }
    try {
        reply(WsMessages.result(id, LovelaceApi.run(ctx, store ?: DashboardStore(null), principal, type, message)))
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: ApiError) {
        reply(WsMessages.error(id, e.code, e.message ?: e.code))
    } catch (e: DashboardException) {
        reply(WsMessages.error(id, "invalid_format", Redaction.string(e.message ?: "Invalid dashboard")))
    } catch (e: YamlException) {
        reply(WsMessages.error(id, "invalid_format", e.message ?: "Invalid YAML"))
    } catch (e: IllegalArgumentException) {
        reply(WsMessages.error(id, "invalid_format", e.message ?: "Invalid request"))
    } catch (e: Throwable) {
        // Any other failure must still answer the request (the client would otherwise wait for its timeout).
        if (e is kotlinx.coroutines.CancellationException) throw e
        reply(WsMessages.error(id, "internal_error", "The server could not run $type"))
    }
    return true
}
