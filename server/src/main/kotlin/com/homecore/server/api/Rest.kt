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
import io.ktor.server.routing.Routing
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.Route
import kotlinx.serialization.Serializable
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
        call.respondJson(HttpStatusCode.OK, JsonArray(ctx.states().map { it.toHaJson() }))
    }

    get("/states/{entity_id}") {
        val state = ctx.entities.states.get(call.parameters["entity_id"].orEmpty())
        if (state == null) {
            call.respondJson(HttpStatusCode.NotFound, buildJsonObject { put("message", "Entity not found.") })
        } else {
            call.respondJson(HttpStatusCode.OK, state.toHaJson())
        }
    }

    post("/services/{domain}/{service}") {
        val domain = call.parameters["domain"].orEmpty()
        val service = call.parameters["service"].orEmpty()
        val declared = call.request.headers[HttpHeaders.ContentLength]?.toLongOrNull()
        if (declared != null && declared > MAX_REST_BODY_BYTES) {
            call.respondJson(HttpStatusCode.PayloadTooLarge, buildJsonObject { put("message", "Request body too large.") })
            return@post
        }
        val bytes = call.receiveChannel().readRemaining(MAX_REST_BODY_BYTES + 1L).readByteArray()
        if (bytes.size > MAX_REST_BODY_BYTES) {
            call.respondJson(HttpStatusCode.PayloadTooLarge, buildJsonObject { put("message", "Request body too large.") })
            return@post
        }
        val text = String(bytes, Charsets.UTF_8)
        val body = if (text.isBlank()) JsonObject(emptyMap())
        else runCatching { HomeCoreJson.parseToJsonElement(text) as? JsonObject }.getOrNull()
        if (body == null) {
            call.respondJson(HttpStatusCode.BadRequest, buildJsonObject { put("message", "Body must be a JSON object.") })
            return@post
        }
        ctx.callService(domain, service, body, ServiceTarget(), Context()).fold(
            onSuccess = {
                // Like HA: answer with the states the call addressed.
                call.respondJson(HttpStatusCode.OK, JsonArray(ctx.resolveTargets(domain, body).map { it.toHaJson() }))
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
}

/** `GET /api/config` and the WebSocket `get_config` command share this shape. */
fun configJson(ctx: ServerContext): JsonObject = buildJsonObject {
    put("version", ctx.version)
    put("location_name", ctx.locationName)
    put("state", "RUNNING")
    put("product", "HomeCore")
    put("time_zone", java.time.ZoneId.systemDefault().id)
    put("components", JsonArray(ctx.states().map { JsonPrimitive(it.entityId.substringBefore('.')) }.distinct().sortedBy { it.content }))
}

suspend fun ApplicationCall.respondJson(status: HttpStatusCode, body: JsonElement) {
    respondText(HomeCoreJson.encodeToString(JsonElement.serializer(), body), ContentType.Application.Json, status)
}
