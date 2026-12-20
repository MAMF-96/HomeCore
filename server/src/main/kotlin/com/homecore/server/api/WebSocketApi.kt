package com.homecore.server.api

import com.homecore.server.MAX_AUTH_FRAME_BYTES
import com.homecore.server.MAX_CONCURRENT_CALLS_PER_CONNECTION
import com.homecore.server.MAX_PRE_AUTH_SESSIONS
import com.homecore.server.MAX_SUBSCRIPTIONS_PER_CONNECTION
import com.homecore.server.ServerContext
import kotlinx.coroutines.sync.Semaphore
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap
import com.homecore.smarthome.entity.Context
import com.homecore.smarthome.entity.ServiceNotFoundException
import com.homecore.smarthome.entity.ServiceTarget
import io.ktor.server.routing.Routing
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

private const val AUTH_TIMEOUT_MS = 10_000L

private val wsLog = LoggerFactory.getLogger("homecore.server.ws")

/**
 * `/api/websocket`, the Home Assistant-compatible protocol: `auth_required` → `auth` → `auth_ok`/`auth_invalid`,
 * then commands carrying an integer `id`. Every command gets a `result`; subscriptions then stream `event`s
 * tagged with the id of the `subscribe_events` command.
 */
fun Routing.webSocketApi(ctx: ServerContext) {
    webSocket("/api/websocket") {
        serveHomeCore(ctx)
    }
}

internal suspend fun DefaultWebSocketServerSession.serveHomeCore(ctx: ServerContext) {
    if (ctx.preAuthSessions.incrementAndGet() > MAX_PRE_AUTH_SESSIONS) {
        ctx.preAuthSessions.decrementAndGet()
        close(CloseReason(CloseReason.Codes.TRY_AGAIN_LATER, "Too many connections"))
        return
    }
    var counted = true
    fun leavePreAuth() {
        if (counted) {
            counted = false
            ctx.preAuthSessions.decrementAndGet()
        }
    }
    val subscriptions = ConcurrentHashMap<Long, Job>()
    try {
        send(text(WsMessages.authRequired(ctx.version)))
        val authenticated = authenticate(ctx)
        leavePreAuth()
        if (!authenticated) {
            close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "Authentication failed"))
            return
        }
        val calls = Semaphore(MAX_CONCURRENT_CALLS_PER_CONNECTION)
        for (frame in incoming) {
            val frameText = frame as? Frame.Text ?: continue
            val raw = readTextOrNull(frameText)
            if (raw == null) {
                reply(WsMessages.error(null, "invalid_format", "Message must be a complete UTF-8 text frame"))
                continue
            }
            handleCommand(ctx, raw, subscriptions, calls)
        }
    } finally {
        leavePreAuth()
        subscriptions.values.forEach { it.cancel() }
    }
}

/** Text of a frame, or null when it is fragmented or not valid UTF-8. */
private fun readTextOrNull(frame: Frame.Text): String? =
    try {
        frame.readText()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

private suspend fun DefaultWebSocketServerSession.authenticate(ctx: ServerContext): Boolean {
    val frame = withTimeoutOrNull(AUTH_TIMEOUT_MS) { incoming.receiveCatching().getOrNull() }
    val raw = (frame as? Frame.Text)?.takeIf { it.data.size <= MAX_AUTH_FRAME_BYTES }?.let(::readTextOrNull)
    val message = raw?.let { parseObject(it) }
    val ok = message != null &&
        message.string("type") == "auth" &&
        ctx.tokens.verify(message.string("access_token"))
    send(text(if (ok) WsMessages.authOk(ctx.version) else WsMessages.authInvalid("Invalid access token")))
    return ok
}

private suspend fun DefaultWebSocketServerSession.handleCommand(
    ctx: ServerContext,
    raw: String,
    subscriptions: ConcurrentHashMap<Long, Job>,
    calls: Semaphore,
) {
    val message = parseObject(raw)
    if (message == null) {
        reply(WsMessages.error(null, "invalid_format", "Message must be a JSON object"))
        return
    }
    val id = message.long("id")
    if (id == null) {
        reply(WsMessages.error(null, "invalid_format", "Message needs an integer id"))
        return
    }
    val type = message.string("type")
    try {
        when (type) {
            "ping" -> reply(WsMessages.pong(id))
            "get_states" -> reply(WsMessages.result(id, JsonArray(ctx.states().map { it.toHaJson() })))
            "get_services" -> reply(WsMessages.result(id, servicesJson(ctx.entities.services.services.value)))
            "get_config" -> reply(WsMessages.result(id, configJson(ctx)))
            "call_service" -> callServiceAsync(ctx, id, message, calls)
            "subscribe_events" -> subscribe(ctx, id, message, subscriptions)
            "unsubscribe_events" -> unsubscribe(id, message, subscriptions)
            else -> reply(WsMessages.error(id, "unknown_command", "Unknown command ${type.orEmpty().take(64)}"))
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        wsLog.warn("WebSocket command '{}' failed", type, e)
        reply(WsMessages.error(id, "unknown_error", "Command failed"))
    }
}

/** Runs `call_service` off the read loop (slow integrations must not block ping or other commands); at most 8 at once. */
private suspend fun DefaultWebSocketServerSession.callServiceAsync(
    ctx: ServerContext,
    id: Long,
    message: JsonObject,
    calls: Semaphore,
) {
    if (!calls.tryAcquire()) {
        reply(WsMessages.error(id, "too_many_requests", "Too many concurrent service calls"))
        return
    }
    launch {
        try {
            callService(ctx, id, message)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            wsLog.warn("call_service failed", e)
            runCatching { reply(WsMessages.error(id, "unknown_error", "Command failed")) }
        } finally {
            calls.release()
        }
    }
}

private suspend fun DefaultWebSocketServerSession.callService(ctx: ServerContext, id: Long, message: JsonObject) {
    val domain = message.string("domain")
    val service = message.string("service")
    if (domain.isNullOrBlank() || service.isNullOrBlank()) {
        reply(WsMessages.error(id, "invalid_format", "call_service needs domain and service"))
        return
    }
    val data = objectField(message, "service_data") ?: run {
        reply(WsMessages.error(id, "invalid_format", "service_data must be an object"))
        return
    }
    val targetObject = objectField(message, "target") ?: run {
        reply(WsMessages.error(id, "invalid_format", "target must be an object"))
        return
    }
    val context = Context()
    ctx.callService(domain, service, data, ServiceTarget.fromData(targetObject), context).fold(
        onSuccess = { reply(WsMessages.result(id, buildJsonObject { put("context", context.toHaJson()) })) },
        onFailure = { e ->
            val code = if (e is ServiceNotFoundException) "not_found" else "service_failed"
            reply(WsMessages.error(id, code, Redaction.string(e.message ?: "Service call failed")))
        },
    )
}

private suspend fun DefaultWebSocketServerSession.subscribe(
    ctx: ServerContext,
    id: Long,
    message: JsonObject,
    subscriptions: ConcurrentHashMap<Long, Job>,
) {
    val eventType = message.string("event_type")
    if (!subscriptions.containsKey(id) && subscriptions.size >= MAX_SUBSCRIPTIONS_PER_CONNECTION) {
        reply(WsMessages.error(id, "too_many_subscriptions", "At most $MAX_SUBSCRIPTIONS_PER_CONNECTION subscriptions per connection"))
        return
    }
    // UNDISPATCHED: the subscription is live before the result goes out, so no event after the result is missed.
    val job = launch(start = CoroutineStart.UNDISPATCHED) {
        ctx.entities.bus.events.collect { event ->
            if (eventType == null || event.type == eventType) reply(WsMessages.event(id, event))
        }
    }
    subscriptions.put(id, job)?.cancel()
    reply(WsMessages.result(id))
}

private suspend fun DefaultWebSocketServerSession.unsubscribe(
    id: Long,
    message: JsonObject,
    subscriptions: ConcurrentHashMap<Long, Job>,
) {
    val job = message.long("subscription")?.let { subscriptions.remove(it) }
    if (job == null) {
        reply(WsMessages.error(id, "not_found", "Subscription not found"))
    } else {
        job.cancel()
        reply(WsMessages.result(id))
    }
}

private suspend fun DefaultWebSocketServerSession.reply(message: JsonObject) = send(text(message))

private fun text(message: JsonObject): Frame.Text = Frame.Text(HomeCoreJson.encodeToString(JsonElement.serializer(), message))

private fun parseObject(raw: String): JsonObject? =
    runCatching { HomeCoreJson.parseToJsonElement(raw) as? JsonObject }.getOrNull()

private fun JsonObject.string(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun JsonObject.long(key: String): Long? = (this[key] as? JsonPrimitive)?.longOrNull

/** An object-valued field: absent or null gives an empty object, a non-object gives null (invalid). */
private fun objectField(message: JsonObject, key: String): JsonObject? = when (val value = message[key]) {
    null, JsonNull -> JsonObject(emptyMap())
    is JsonObject -> value
    else -> null
}
