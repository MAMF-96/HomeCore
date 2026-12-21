package com.homecore.server.api

import com.homecore.server.ServerContext
import com.homecore.server.auth.AuthException
import com.homecore.server.auth.Principal
import com.homecore.server.auth.Role
import com.homecore.server.auth.TokenInfo
import com.homecore.server.recorder.HistoryLimits
import com.homecore.server.recorder.HistoryTooLargeException
import com.homecore.smarthome.entity.StateMachine
import com.homecore.smarthome.model.CommandFailedException
import com.homecore.smarthome.model.IntegrationConfig
import com.homecore.smarthome.model.SECRET_OPTION_KEYS
import com.homecore.smarthome.model.IntegrationHealth
import io.ktor.server.websocket.DefaultWebSocketServerSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.datetime.Clock
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlin.time.Duration.Companion.days

/** Commands only admins (owner, admin) may run. Everything else is open to every authenticated user. */
val ADMIN_COMMANDS = setOf(
    "homecore/integrations/list",
    "homecore/integrations/upsert",
    "homecore/integrations/remove",
    "homecore/integrations/hue_pair",
    "homecore/integrations/discover",
    "homecore/integrations/action",
    "homekit/status",
    "homekit/configure",
    "homekit/show_setup",
    "homekit/reset_pairings",
    "homecore/users/list",
    "homecore/users/create",
)

private val integrationJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

/**
 * Commands beyond the M0.3 core set: auth, history, registries, and the admin commands. Returns false for an
 * unknown command (the caller answers `unknown_command`).
 */
internal suspend fun DefaultWebSocketServerSession.handleExtendedCommand(
    ctx: ServerContext,
    principal: Principal,
    id: Long,
    type: String,
    message: JsonObject,
): Boolean {
    if (type in ADMIN_COMMANDS && !principal.isAdmin) {
        reply(WsMessages.error(id, "unauthorized", "Admin access required"))
        return true
    }
    when (type) {
        "auth/current_user" -> reply(WsMessages.result(id, buildJsonObject {
            put("id", principal.userId)
            put("name", principal.name)
            put("username", principal.username)
            put("role", principal.role.wire)
            put("is_owner", principal.role == Role.OWNER)
            put("is_admin", principal.isAdmin)
        }))
        "auth/list_tokens" -> reply(WsMessages.result(id, JsonArray(ctx.auth.listTokens(principal).map(::tokenJson))))
        "auth/revoke_token" -> {
            val tokenId = message.string("token_id")
            if (tokenId.isNullOrBlank()) {
                reply(WsMessages.error(id, "invalid_format", "token_id is required"))
            } else {
                try {
                    ctx.auth.revokeToken(principal, tokenId)
                    reply(WsMessages.result(id))
                } catch (e: AuthException) {
                    reply(WsMessages.error(id, e.code, e.message ?: "Could not revoke the token"))
                }
            }
        }
        "auth/long_lived_access_token" -> {
            val name = message.string("client_name")
            if (name.isNullOrBlank()) {
                reply(WsMessages.error(id, "invalid_format", "client_name is required"))
            } else {
                val lifespan = (message["lifespan"] as? JsonPrimitive)?.intOrNull ?: 3650
                try {
                    reply(WsMessages.result(id, JsonPrimitive(ctx.auth.createLongLivedToken(principal, name, lifespan))))
                } catch (e: AuthException) {
                    reply(WsMessages.error(id, e.code, e.message ?: "Could not create the token"))
                }
            }
        }
        "history/history_during_period" -> historyDuringPeriod(ctx, principal, id, message)
        "config/area_registry/list" -> reply(WsMessages.result(id, JsonArray(ctx.entities.registries.areas.value.values.map { a ->
            buildJsonObject {
                put("area_id", a.id)
                put("name", a.name)
                put("floor_id", a.floorId)
                put("icon", a.icon)
                put("aliases", JsonArray(a.aliases.map(::JsonPrimitive)))
            }
        })))
        "config/device_registry/list" -> reply(WsMessages.result(id, JsonArray(ctx.entities.registries.devices.value.values.map { d ->
            buildJsonObject {
                put("id", d.id)
                put("name", d.name)
                put("name_by_user", d.nameByUser)
                put("manufacturer", d.manufacturer)
                put("model", d.model)
                put("sw_version", d.swVersion)
                put("area_id", d.areaId)
                put("suggested_area", d.suggestedArea)
                put("config_entries", JsonArray(listOfNotNull(d.integrationId).map(::JsonPrimitive)))
                put("disabled_by", if (d.disabled) "user" else null)
                put("labels", JsonArray(d.labels.map(::JsonPrimitive)))
                // HomeCore extensions, used by the app to rebuild its device cards.
                put("hc_name_ar", d.nameAr)
                put("hc_protocol", d.protocol)
                put("hc_address", d.address?.let(Redaction::string))
                put("hc_legacy_type", d.legacyType)
            }
        })))
        "config/entity_registry/list" -> reply(WsMessages.result(id, JsonArray(ctx.entities.registries.entities.value.values.map { e ->
            buildJsonObject {
                put("entity_id", e.entityId)
                put("unique_id", e.uniqueId)
                put("platform", e.platform)
                put("device_id", e.deviceId)
                put("area_id", e.areaId)
                put("name", e.name)
                put("original_name", e.originalName)
                put("translation_key", e.translationKey)
                put("device_class", e.deviceClass)
                put("unit_of_measurement", e.unitOfMeasurement)
                put("icon", e.icon)
                put("disabled_by", if (e.disabled) "user" else null)
                put("hidden_by", if (e.hidden) "user" else null)
                put("labels", JsonArray(e.labels.map(::JsonPrimitive)))
            }
        })))
        "homecore/integrations/list" -> {
            val hub = ctx.hub ?: return notSupported(id)
            val live = hub.integrations.value.associateBy { it.config.id }
            reply(WsMessages.result(id, JsonArray(hub.integrationConfigs().map { config ->
                val status = live[config.id]
                buildJsonObject {
                    redactedConfig(config).forEach { (k, v) -> put(k, v) }
                    put("health", when (val h = status?.health ?: IntegrationHealth.Stopped) {
                        IntegrationHealth.Online -> "online"
                        IntegrationHealth.Connecting -> "connecting"
                        IntegrationHealth.Stopped -> "stopped"
                        is IntegrationHealth.Failed -> "failed: " + Redaction.string(h.message).take(200)
                    })
                    put("device_count", status?.deviceCount ?: 0)
                }
            })))
        }
        "homecore/integrations/upsert" -> {
            val hub = ctx.hub ?: return notSupported(id)
            val raw = message["config"] as? JsonObject ?: run {
                reply(WsMessages.error(id, "invalid_format", "config must be an object"))
                return true
            }
            val toSave = when (val outcome = mergeIntegrationUpsert(raw, hub.integrationConfigs().firstOrNull { it.id == raw.string("id").orEmpty() && it.id.isNotBlank() })) {
                is UpsertOutcome.Ok -> outcome.config
                is UpsertOutcome.Rejected -> {
                    reply(WsMessages.error(id, "invalid_format", outcome.message))
                    return true
                }
            }
            reply(WsMessages.result(id, redactedConfig(hub.addIntegration(toSave))))
        }
        "homecore/integrations/hue_pair" -> {
            val hub = ctx.hub ?: return notSupported(id)
            val host = message.string("host")?.trim().orEmpty()
            val port = (message["port"] as? JsonPrimitive)?.intOrNull ?: 443
            if (host.isBlank() || host.length > 255 || port !in 1..65535) {
                reply(WsMessages.error(id, "invalid_format", "host (and optional port) are required"))
                return true
            }
            // Waits for the link button (up to 30 s): answered from its own coroutine so the socket stays usable.
            val timeout = ((message["timeout_ms"] as? JsonPrimitive)?.intOrNull ?: 30_000).coerceIn(1_000, 60_000).toLong()
            launch {
                try {
                    val r = hub.pairHue(host, port, timeoutMs = timeout)
                    reply(WsMessages.result(id, buildJsonObject {
                        put("app_key", r.appKey); put("fingerprint", r.fingerprint); put("bridge_id", r.bridgeId); put("name", r.name)
                    }))
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    reply(WsMessages.error(id, "pairing_failed", Redaction.string(e.message ?: "Hue pairing failed").take(200)))
                }
            }
        }
        "homecore/integrations/discover" -> {
            val hub = ctx.hub ?: return notSupported(id)
            launch {
                val found = kotlinx.coroutines.withTimeoutOrNull(20_000) { hub.discoverNetworkDevices(cloudFallback = true) }.orEmpty()
                reply(WsMessages.result(id, JsonArray(found.map { d ->
                    buildJsonObject {
                        put("id", d.id); put("kind", d.kind.name); put("host", d.host); put("port", d.port)
                        put("label", d.label); put("detail", d.detail); put("unique_id", d.uniqueId); put("model", d.model)
                    }
                })))
            }
        }
        "homecore/integrations/remove" -> {
            val hub = ctx.hub ?: return notSupported(id)
            val integrationId = message.string("entry_id")
            if (integrationId == null || hub.integrationConfigs().none { it.id == integrationId }) {
                reply(WsMessages.error(id, "not_found", "Integration not found"))
            } else {
                hub.removeIntegration(integrationId)
                reply(WsMessages.result(id))
            }
        }
        "homecore/integrations/action" -> {
            val hub = ctx.hub ?: return notSupported(id)
            val entryId = message.string("entry_id")
            val action = message.string("action")
            val params = message["params"] as? JsonObject ?: JsonObject(emptyMap())
            if (entryId == null || action == null) {
                reply(WsMessages.error(id, "invalid_format", "entry_id and action are required"))
            } else {
                // Admin actions (inclusion, exclusion, commissioning, ...) may take a while; answered from their own coroutine.
                launch { replyHomekitOrError(id) { Redaction.element(hub.integrationAction(entryId, action, params)) } }
            }
        }
        "homekit/status" -> {
            val bridge = ctx.homekit ?: return notSupported(id)
            replyHomekitOrError(id) { bridge.status() }
        }
        "homekit/configure" -> {
            val bridge = ctx.homekit ?: return notSupported(id)
            val exposed = when (val raw = message["exposed"]) {
                null -> null
                is JsonArray -> raw.map { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content ?: run {
                    reply(WsMessages.error(id, "invalid_format", "exposed must be a list of entity ids"))
                    return true
                } }
                else -> {
                    reply(WsMessages.error(id, "invalid_format", "exposed must be a list of entity ids"))
                    return true
                }
            }
            val enabled = (message["enabled"] as? JsonPrimitive)?.booleanOrNull
            val port = (message["port"] as? JsonPrimitive)?.intOrNull
            replyHomekitOrError(id) { bridge.configure(enabled, message.string("name"), port, exposed) }
        }
        "homekit/show_setup" -> {
            val bridge = ctx.homekit ?: return notSupported(id)
            replyHomekitOrError(id) { bridge.showSetup() }
        }
        "homekit/reset_pairings" -> {
            val bridge = ctx.homekit ?: return notSupported(id)
            replyHomekitOrError(id) { bridge.resetPairings() }
        }
        "homecore/users/list" -> reply(WsMessages.result(id, JsonArray(ctx.auth.users().map { u ->
            buildJsonObject {
                put("id", u.id)
                put("username", u.username)
                put("name", u.name)
                put("role", u.role.wire)
                put("is_active", u.active)
            }
        })))
        "homecore/users/create" -> {
            val role = Role.parse(message.string("role") ?: "user")
            val username = message.string("username")
            val password = message.string("password")
            if (role == null || username == null || password == null) {
                reply(WsMessages.error(id, "invalid_format", "username, password and role (admin|user) are required"))
                return true
            }
            if (role == Role.ADMIN && principal.role != Role.OWNER) {
                reply(WsMessages.error(id, "unauthorized", "Only the owner can create admins"))
                return true
            }
            try {
                val user = withContext(Dispatchers.Default) {
                    ctx.auth.createUser(message.string("name") ?: username, username, password, role)
                }
                reply(WsMessages.result(id, buildJsonObject {
                    put("id", user.id)
                    put("username", user.username)
                    put("name", user.name)
                    put("role", user.role.wire)
                }))
            } catch (e: AuthException) {
                reply(WsMessages.error(id, e.code, e.message ?: "Could not create the user"))
            }
        }
        else -> return handleLovelaceCommand(ctx, principal, id, type, message) || handleAutomationCommand(ctx, principal, id, type, message)
    }
    return true
}

/** Replies with [block]'s result; a rejected request answers `invalid_format` and any other failure `failed`, both redacted. */
private suspend fun DefaultWebSocketServerSession.replyHomekitOrError(id: Long, block: suspend () -> JsonElement) {
    try {
        reply(WsMessages.result(id, block()))
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: CommandFailedException) {
        reply(WsMessages.error(id, "invalid_format", Redaction.string(e.message ?: "Request rejected").take(200)))
    } catch (e: Exception) {
        reply(WsMessages.error(id, "failed", Redaction.string(e.message ?: "Request failed").take(200)))
    }
}

private suspend fun DefaultWebSocketServerSession.notSupported(id: Long): Boolean {
    reply(WsMessages.error(id, "not_supported", "Not available on this server"))
    return true
}

/** An integration config without its password (and with any credential in URLs removed). */
fun redactedConfig(config: IntegrationConfig): JsonObject {
    val encoded = integrationJson.encodeToJsonElement(IntegrationConfig.serializer(), config).jsonObject
    val redacted = Redaction.element(encoded) as JsonObject
    val options = JsonObject(config.options.mapValues { (k, v) -> JsonPrimitive(if (k in SECRET_OPTION_KEYS && v.isNotEmpty()) Redaction.REDACTED else v) })
    return JsonObject(redacted + ("options" to options) + ("has_password" to JsonPrimitive(config.password.isNotEmpty())))
}

/**
 * `history/history_during_period`: `start_time` (ISO), optional `end_time`, `entity_ids` (list), and the flags
 * `include_start_time_state` (default true), `minimal_response`, `no_attributes`. Result in compressed format.
 * The span is clamped to [HistoryLimits.MAX_SPAN_DAYS]; more than [HistoryLimits.MAX_ENTITY_IDS] entities, a malformed
 * list, or a result over [HistoryLimits.MAX_ROWS] rows is an error (never a silent truncation).
 */
private suspend fun DefaultWebSocketServerSession.historyDuringPeriod(ctx: ServerContext, principal: Principal, id: Long, message: JsonObject) {
    val recorder = ctx.recorder ?: run {
        reply(WsMessages.error(id, "not_supported", "Recorder is disabled"))
        return
    }
    val start = message.string("start_time")?.let(::parseTime) ?: run {
        reply(WsMessages.error(id, "invalid_start_time", "Invalid start_time"))
        return
    }
    val end = message.string("end_time")?.let { parseTime(it) ?: run {
        reply(WsMessages.error(id, "invalid_end_time", "Invalid end_time"))
        return
    } } ?: Clock.System.now()
    if (end < start) {
        reply(WsMessages.error(id, "invalid_end_time", "end_time is before start_time"))
        return
    }
    val ids = try {
        parseEntityIds(message["entity_ids"])
    } catch (e: IllegalArgumentException) {
        reply(WsMessages.error(id, "invalid_entity_ids", "entity_ids must be a list of entity ids"))
        return
    }
    if (ids != null && ids.size > HistoryLimits.MAX_ENTITY_IDS) {
        reply(WsMessages.error(id, "too_many_entities", "At most ${HistoryLimits.MAX_ENTITY_IDS} entities per request"))
        return
    }
    if (ids != null && ids.any { !StateMachine.isValidEntityId(it) }) {
        reply(WsMessages.error(id, "invalid_entity_ids", "Invalid entity_ids"))
        return
    }
    fun flag(key: String, default: Boolean) = (message[key] as? JsonPrimitive)?.booleanOrNull ?: default
    val noAttributes = flag("no_attributes", false)
    val rows = try {
        recorder.statesDuring(
            start, HistoryLimits.clampEnd(start, end), ids,
            includeStartState = flag("include_start_time_state", true),
            noAttributes = noAttributes,
        )
    } catch (e: HistoryTooLargeException) {
        reply(WsMessages.error(id, "too_large", e.message ?: "History is too large"))
        return
    }
    reply(WsMessages.result(id, CompressedStates.history(rows.filterKeys { ctx.canSeeEntity(principal, it) }, flag("minimal_response", false), noAttributes) as JsonElement))
}

/** `entity_ids` as a list (or one id). Absent or null gives null; anything else that is not a string list throws. */
private fun parseEntityIds(raw: JsonElement?): List<String>? = when (raw) {
    null, JsonNull -> null
    is JsonArray -> raw.map { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content ?: throw IllegalArgumentException("entity id") }
    is JsonPrimitive -> listOf(raw.takeIf { it.isString }?.content ?: throw IllegalArgumentException("entity id"))
    else -> throw IllegalArgumentException("entity_ids")
}

private fun JsonElement.isRedactionMarker(): Boolean =
    (this as? JsonPrimitive)?.let { it.isString && it.content == Redaction.REDACTED } == true

/** A token as `auth/list_tokens` shows it: no secret, no hash. */
private fun tokenJson(token: TokenInfo): JsonObject = buildJsonObject {
    put("id", token.id)
    put("kind", token.kind)
    put("user_id", token.userId)
    put("name", token.name)
    put("client_id", token.clientId)
    put("role", token.role?.wire)
    put("created_at", token.createdAt)
    put("last_used_at", token.lastUsedAt)
    put("expires_at", token.expiresAt)
}
