package com.homecore.server.api

import com.homecore.server.ServerContext
import com.homecore.smarthome.entity.Context
import com.homecore.smarthome.entity.ServiceNotFoundException
import com.homecore.smarthome.entity.ServiceTarget
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.auth.authenticate
import io.ktor.server.request.receiveChannel
import io.ktor.utils.io.readRemaining
import kotlinx.io.readByteArray
import com.homecore.server.MAX_REST_BODY_BYTES
import io.ktor.http.HttpHeaders
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.Routing
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.Route
import kotlinx.serialization.Serializable
import com.homecore.server.auth.Principal
import com.homecore.server.recorder.HistoryLimits
import com.homecore.server.recorder.HistoryTooLargeException
import com.homecore.smarthome.entity.StateMachine
import io.ktor.server.auth.principal
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import kotlin.time.Duration.Companion.days
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Name of the bearer authentication provider that guards the REST routes under /api. */
const val BEARER_PROVIDER = "homecore-bearer"

@Serializable
data class HealthResponse(val status: String, val version: String)

@Serializable
data class MessageResponse(val message: String)

/** Unauthenticated liveness probe for Docker, systemd and load balancers. */
fun Routing.healthRoutes(ctx: ServerContext) {
    get("/healthz") {
        call.respond(HealthResponse(status = "ok", version = ctx.version))
    }
}

/**
 * HA-style REST facade under `/api/`. Every route requires `Authorization: Bearer <token>` (Ktor bearer provider,
 * registered in [homecoreModule] with the token store). The WebSocket at `/api/websocket` is registered separately
 * and authenticates with its own `auth` message.
 */
fun Routing.restApi(ctx: ServerContext) {
    route("/api") {
        // A backup download is authorised by the one-time token an admin asked for over the WebSocket (60 s, single use).
        get("/backup/download/{token}") {
            val file = ctx.backups?.redeemDownloadToken(call.parameters["token"].orEmpty())
            if (file == null) {
                call.respondJson(HttpStatusCode.NotFound, buildJsonObject { put("message", "Unknown or expired download token") })
            } else {
                call.response.headers.append(HttpHeaders.ContentDisposition, io.ktor.http.ContentDisposition.Attachment.withParameter(io.ktor.http.ContentDisposition.Parameters.FileName, file.fileName.toString()).toString())
                call.response.headers.append(HttpHeaders.CacheControl, "no-store")
                call.respond(io.ktor.server.http.content.LocalFileContent(file.toFile(), ContentType.Application.OctetStream))
            }
        }
        // Media and speech: authorised by the signed, short-lived token in the path (speakers cannot send a bearer token).
        get("/media/{token}") {
            when (val content = ctx.media?.serve(call.parameters["token"].orEmpty())) {
                null -> call.respondJson(HttpStatusCode.NotFound, buildJsonObject { put("message", "Unknown or expired media URL") })
                is com.homecore.server.media.MediaContent.File -> {
                    call.response.headers.append(HttpHeaders.CacheControl, "no-store")
                    call.response.headers.append("X-Content-Type-Options", "nosniff")
                    call.respond(io.ktor.server.http.content.LocalFileContent(content.path.toFile(), ContentType.parse(content.mime)))
                }
                is com.homecore.server.media.MediaContent.Bytes -> {
                    call.response.headers.append(HttpHeaders.CacheControl, "no-store")
                    call.response.headers.append("X-Content-Type-Options", "nosniff")
                    call.respondBytes(content.bytes, ContentType.parse(content.mime))
                }
            }
        }
        authenticate(BEARER_PROVIDER) {
            restRoutes(ctx)
        }
    }
}

private fun Route.restRoutes(ctx: ServerContext) {
    get("/") {
        call.respondJson(HttpStatusCode.OK, buildJsonObject { put("message", "API running.") })
    }

    get("/states") {
        val me = call.principal<Principal>()!!
        call.respondJson(HttpStatusCode.OK, JsonArray(ctx.statesFor(me).map { it.toHaJson() }))
    }

    get("/states/{entity_id}") {
        val state = ctx.entities.states.get(call.parameters["entity_id"].orEmpty())
        if (state == null) {
            call.respondJson(HttpStatusCode.NotFound, buildJsonObject { put("message", "Entity not found.") })
        } else {
            call.respondJson(HttpStatusCode.OK, ctx.visibleState(call.principal<Principal>()!!, state).toHaJson())
        }
    }

    post("/services/{domain}/{service}") {
        val domain = call.parameters["domain"].orEmpty()
        val service = call.parameters["service"].orEmpty()
        val text = call.receiveLimitedText() ?: run {
            call.respondJson(HttpStatusCode.PayloadTooLarge, buildJsonObject { put("message", "Request body too large.") })
            return@post
        }
        val body = if (text.isBlank()) JsonObject(emptyMap())
        else runCatching { HomeCoreJson.parseToJsonElement(text) as? JsonObject }.getOrNull()
        if (body == null) {
            call.respondJson(HttpStatusCode.BadRequest, buildJsonObject { put("message", "Body must be a JSON object.") })
            return@post
        }
        val me = call.principal<Principal>()!!
        if (!ctx.mayCallService(me, domain, service)) {
            call.respondJson(HttpStatusCode.Forbidden, buildJsonObject { put("message", "Admin access required for this service.") })
            return@post
        }
        ctx.callService(domain, service, body, ServiceTarget(), Context(userId = me.userId, isAdmin = me.isAdmin, source = "rest")).fold(
            onSuccess = {
                // Like HA: answer with the states the call addressed.
                call.respondJson(HttpStatusCode.OK, JsonArray(ctx.resolveTargets(domain, body).map { ctx.visibleState(call.principal<Principal>()!!, it).toHaJson() }))
            },
            onFailure = { e ->
                val status = if (e is ServiceNotFoundException) HttpStatusCode.NotFound else HttpStatusCode.BadRequest
                val message = if (e is ServiceNotFoundException) "Service not found." else e.message ?: "Service call failed."
                call.respondJson(status, buildJsonObject { put("message", Redaction.string(message)) })
            },
        )
    }

    get("/config") {
        call.respondJson(HttpStatusCode.OK, configJson(ctx))
    }

    // Gives the calling app what it needs to verify this server later (see ServerIdentity). Needs a valid token.
    post("/identity/enroll") {
        val keyId = ctx.identity.newKeyId()
        call.respondJson(HttpStatusCode.OK, buildJsonObject {
            put("instance_id", ctx.identity.instanceId)
            put("key_id", keyId)
            put("secret", ctx.identity.secretFor(keyId))
        })
    }

    automationConfigRoutes(ctx)

    get("/history/period") { historyPeriod(ctx, null) }
    get("/history/period/{start}") { historyPeriod(ctx, call.parameters["start"]) }

    post("/pairing/start") {
        val principal = call.principal<Principal>()
        if (principal == null || !principal.isAdmin) {
            call.respondJson(HttpStatusCode.Forbidden, buildJsonObject { put("message", "Admin only.") })
            return@post
        }
        // Never the Host header: a client-chosen host would end up in a QR code others trust.
        val offer = ctx.pairing.start(principal, ctx.pairingHost, ctx.port)
        call.respondJson(HttpStatusCode.OK, buildJsonObject {
            put("code", offer.code)
            put("payload", offer.payload)
            put("expires_at", offer.expiresAt.toString())
        })
    }
}

/**
 * `GET /api/history/period[/{start}]?filter_entity_id=a,b&end_time=…&minimal_response&no_attributes`. The span is
 * clamped to [HistoryLimits.MAX_SPAN_DAYS], at most [HistoryLimits.MAX_ENTITY_IDS] entities are accepted, and a result
 * over [HistoryLimits.MAX_ROWS] rows is refused with 400 (never silently truncated).
 */
private suspend fun io.ktor.server.routing.RoutingContext.historyPeriod(ctx: ServerContext, startParam: String?) {
    val recorder = ctx.recorder ?: run {
        call.respondJson(HttpStatusCode.NotFound, buildJsonObject { put("message", "Recorder is disabled.") })
        return
    }
    suspend fun bad(message: String) = call.respondJson(HttpStatusCode.BadRequest, buildJsonObject { put("message", message) })
    val now = Clock.System.now()
    val start = if (startParam == null) now - 1.days else parseTime(startParam) ?: return bad("Invalid datetime")
    val endParam = call.request.queryParameters["end_time"]
    val end = if (endParam == null) start + 1.days else parseTime(endParam) ?: return bad("Invalid end_time")
    if (end < start) return bad("end_time is before the start")
    val ids = call.request.queryParameters["filter_entity_id"]
        ?.split(',')?.map { it.trim().lowercase() }?.filter { it.isNotEmpty() }
    if (ids != null && ids.size > HistoryLimits.MAX_ENTITY_IDS) return bad("At most ${HistoryLimits.MAX_ENTITY_IDS} entities per request")
    if (ids != null && ids.any { !StateMachine.isValidEntityId(it) }) return bad("Invalid filter_entity_id")
    val params = call.request.queryParameters
    val me = call.principal<Principal>()!!
    val rows = try {
        recorder.statesDuring(
            start, HistoryLimits.clampEnd(start, end), ids,
            includeStartState = !params.contains("skip_initial_state"),
            noAttributes = params.contains("no_attributes"),
        )
    } catch (e: HistoryTooLargeException) {
        return bad(e.message ?: "History is too large")
    }
    call.respondJson(HttpStatusCode.OK, CompressedStates.restHistory(rows.filterKeys { ctx.canSeeEntity(me, it) }, params.contains("minimal_response"), params.contains("no_attributes")))
}

/** ISO-8601 instant; a `+` offset that arrived as a space (unencoded query) is accepted too. */
fun parseTime(value: String): Instant? = runCatching { Instant.parse(value.trim().replace(' ', '+')) }.getOrNull()

/** `GET /api/config` and the WebSocket `get_config` command share this shape. */
fun configJson(ctx: ServerContext): JsonObject = buildJsonObject {
    put("version", ctx.version)
    put("location_name", ctx.locationName)
    put("state", "RUNNING")
    put("product", "HomeCore")
    put("time_zone", java.time.ZoneId.systemDefault().id)
    put("components", JsonArray(ctx.states().map { JsonPrimitive(it.entityId.substringBefore('.')) }.distinct().sortedBy { it.content }))
}

/** The request body as UTF-8 text, or null when it is larger than [MAX_REST_BODY_BYTES]. */
suspend fun ApplicationCall.receiveLimitedText(): String? {
    val declared = request.headers[HttpHeaders.ContentLength]?.toLongOrNull()
    if (declared != null && declared > MAX_REST_BODY_BYTES) return null
    val bytes = receiveChannel().readRemaining(MAX_REST_BODY_BYTES + 1L).readByteArray()
    if (bytes.size > MAX_REST_BODY_BYTES) return null
    return String(bytes, Charsets.UTF_8)
}

suspend fun ApplicationCall.respondJson(status: HttpStatusCode, body: JsonElement) {
    respondText(HomeCoreJson.encodeToString(JsonElement.serializer(), body), ContentType.Application.Json, status)
}
