package com.homecore.server.api

import com.homecore.server.MAX_AUTH_FRAME_BYTES
import com.homecore.server.MAX_CONCURRENT_CALLS_PER_CONNECTION
import com.homecore.server.MAX_PRE_AUTH_SESSIONS
import com.homecore.server.MAX_SUBSCRIPTIONS_PER_CONNECTION
import com.homecore.server.ServerContext
import com.homecore.server.auth.AuthService
import com.homecore.server.auth.Principal
import com.homecore.smarthome.entity.EntityState
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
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
import kotlinx.serialization.json.booleanOrNull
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
    val heavy = SlidingWindowLimiter(HEAVY_COMMANDS_PER_SECOND, 1_000)
    val revocation = RevocableSession()
    var registeredDigest: String? = null
    try {
        send(text(WsMessages.authRequired(ctx.version)))
        val authed = authenticate(ctx)
        leavePreAuth()
        if (authed == null) {
            close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "Authentication failed"))
            return
        }
        registeredDigest = authed.digest
        ctx.sessions.add(authed.digest, revocation)
        val calls = Semaphore(MAX_CONCURRENT_CALLS_PER_CONNECTION)
        coroutineScope {
            // The reader: one command at a time, each after the token was checked again.
            val reader = launch {
                for (frame in incoming) {
                    val frameText = frame as? Frame.Text ?: continue
                    val raw = readTextOrNull(frameText)
                    if (raw == null) {
                        reply(WsMessages.error(null, "invalid_format", "Message must be a complete UTF-8 text frame"))
                        continue
                    }
                    val live = ctx.auth.authenticate(authed.token)
                    if (live == null) {
                        expire(TOKEN_NO_LONGER_VALID)
                        break
                    }
                    handleCommand(ctx, live, raw, subscriptions, calls, heavy)
                }
            }
            // The token is checked again on a timer too, so an idle connection notices expiry or disabling.
            val checker = launch {
                while (true) {
                    delay(ctx.sessionRecheckMillis)
                    val live = ctx.auth.authenticate(authed.token)
                    if (live == null) {
                        expire(TOKEN_NO_LONGER_VALID)
                        reader.cancel()
                        break
                    }
                }
            }
            // Revocation closes the session at once.
            val watcher = launch {
                revocation.awaitRevoked()
                expire(TOKEN_NO_LONGER_VALID)
                reader.cancel()
            }
            reader.join()
            checker.cancel()
            watcher.cancel()
        }
    } finally {
        leavePreAuth()
        subscriptions.values.forEach { it.cancel() }
        registeredDigest?.let { ctx.sessions.remove(it, revocation) }
    }
}

private const val TOKEN_NO_LONGER_VALID = "Token is no longer valid"

/** Tells the client why the session ends (an `auth_invalid` message), then closes it. */
private suspend fun DefaultWebSocketServerSession.expire(reason: String) {
    runCatching { send(text(WsMessages.authInvalid(reason))) }
    runCatching { close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, reason)) }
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

/** The token a session authenticated with: its digest is what revocation looks up. */
private class AuthenticatedSession(val token: String, val digest: String, val principal: Principal)

private suspend fun DefaultWebSocketServerSession.authenticate(ctx: ServerContext): AuthenticatedSession? {
    val frame = withTimeoutOrNull(AUTH_TIMEOUT_MS) { incoming.receiveCatching().getOrNull() }
    val raw = (frame as? Frame.Text)?.takeIf { it.data.size <= MAX_AUTH_FRAME_BYTES }?.let(::readTextOrNull)
    val message = raw?.let { parseObject(it) }
    val token = if (message != null && message.string("type") == "auth") message.string("access_token") else null
    val principal = ctx.auth.authenticate(token)
    send(text(if (principal != null) WsMessages.authOk(ctx.version) else WsMessages.authInvalid("Invalid access token")))
    return if (principal != null && token != null) AuthenticatedSession(token, AuthService.sha256Hex(token), principal) else null
}

private suspend fun DefaultWebSocketServerSession.handleCommand(
    ctx: ServerContext,
    principal: Principal,
    raw: String,
    subscriptions: ConcurrentHashMap<Long, Job>,
    calls: Semaphore,
    heavy: SlidingWindowLimiter,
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
    if (type in HEAVY_COMMANDS && !heavy.tryAcquire()) {
        reply(WsMessages.error(id, "rate_limited", "Too many requests: slow down"))
        return
    }
    try {
        when (type) {
            "ping" -> reply(WsMessages.pong(id))
            "get_states" -> reply(WsMessages.result(id, JsonArray(ctx.statesFor(principal).map { it.toHaJson() })))
            "get_services" -> reply(WsMessages.result(id, servicesJson(ctx.entities.services.services.value)))
            "get_config" -> reply(WsMessages.result(id, configJson(ctx)))
            "call_service" -> callServiceAsync(ctx, principal, id, message, calls)
            "subscribe_events" -> subscribe(ctx, principal, id, message, subscriptions)
            "unsubscribe_events" -> unsubscribe(id, message, subscriptions)
            "subscribe_entities" -> subscribeEntities(ctx, principal, id, message, subscriptions)
            else -> if (!handleSystemCommand(ctx, principal, id, type.orEmpty(), message, subscriptions) && !handlePhase5Command(ctx, principal, id, type.orEmpty(), message, subscriptions) && !handleExtendedCommand(ctx, principal, id, type.orEmpty(), message)) reply(WsMessages.error(id, "unknown_command", "Unknown command ${type.orEmpty().take(64)}"))
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        wsLog.warn("WebSocket command '{}' failed", type, e)
        reply(WsMessages.error(id, "unknown_error", "Command failed"))
    }
}

/**
 * `subscribe_entities` (Home Assistant compressed format): first an event with `a` (every entity, or the
 * `entity_ids` asked for), then events with `c` (per-entity diffs: `+` added/changed, `-` removed attribute keys),
 * `a` (new entities) and `r` (removed entities). Diffs are computed against what this subscription last sent, from
 * the state machine's snapshots, so no change is lost or applied twice; fast bursts may be coalesced.
 */
private suspend fun DefaultWebSocketServerSession.subscribeEntities(
    ctx: ServerContext,
    principal: Principal,
    id: Long,
    message: JsonObject,
    subscriptions: ConcurrentHashMap<Long, Job>,
) {
    val filter = when (val ids = message["entity_ids"]) {
        null, JsonNull -> null
        is JsonArray -> ids.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }.toSet()
        else -> {
            reply(WsMessages.error(id, "invalid_format", "entity_ids must be a list"))
            return
        }
    }
    if (!subscriptions.containsKey(id) && subscriptions.size >= MAX_SUBSCRIPTIONS_PER_CONNECTION) {
        reply(WsMessages.error(id, "too_many_subscriptions", "At most $MAX_SUBSCRIPTIONS_PER_CONNECTION subscriptions per connection"))
        return
    }
    // LAZY: the result goes out first, then the initial `a` event, then diffs.
    val job = launch(start = CoroutineStart.LAZY) {
        var sent: Map<String, EntityState>? = null
        ctx.entities.states.states.collect { all ->
            val current = (if (filter == null) all else all.filterKeys { it in filter }).mapValues { (_, st) -> ctx.visibleState(principal, st) }
            val previous = sent
            val event = if (previous == null) {
                buildJsonObject { put("a", JsonObject(current.mapValues { CompressedStates.full(it.value) })) }
            } else {
                entityDiffEvent(previous, current)
            }
            sent = current
            if (event != null) reply(buildJsonObject {
                put("id", id)
                put("type", "event")
                put("event", event)
            })
        }
    }
    subscriptions.put(id, job)?.cancel()
    reply(WsMessages.result(id))
    job.start()
}

/** The `subscribe_entities` event between two snapshots, or null when nothing changed. */
internal fun entityDiffEvent(previous: Map<String, EntityState>, current: Map<String, EntityState>): JsonObject? {
    val added = LinkedHashMap<String, JsonElement>()
    val changed = LinkedHashMap<String, JsonElement>()
    for ((entityId, state) in current) {
        val old = previous[entityId]
        when {
            old == null -> added[entityId] = CompressedStates.full(state)
            old !== state && old != state -> CompressedStates.diff(old, state)?.let { changed[entityId] = it }
        }
    }
    val removed = previous.keys.filter { it !in current }
    if (added.isEmpty() && changed.isEmpty() && removed.isEmpty()) return null
    return buildJsonObject {
        if (added.isNotEmpty()) put("a", JsonObject(added))
        if (changed.isNotEmpty()) put("c", JsonObject(changed))
        if (removed.isNotEmpty()) put("r", JsonArray(removed.map(::JsonPrimitive)))
    }
}

/** Runs `call_service` off the read loop (slow integrations must not block ping or other commands); at most 8 at once. */
private suspend fun DefaultWebSocketServerSession.callServiceAsync(
    ctx: ServerContext,
    principal: Principal,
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
            callService(ctx, principal, id, message)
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

private suspend fun DefaultWebSocketServerSession.callService(ctx: ServerContext, principal: Principal, id: Long, message: JsonObject) {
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
    if (!ctx.mayCallService(principal, domain, service)) {
        reply(WsMessages.error(id, "unauthorized", "Admin access required for this service"))
        return
    }
    val context = Context(userId = principal.userId, isAdmin = principal.isAdmin, source = "ws")
    val wantsResponse = (message["return_response"] as? JsonPrimitive)?.booleanOrNull == true
    ctx.callServiceWithResponse(domain, service, data, ServiceTarget.fromData(targetObject), context).fold(
        onSuccess = { response ->
            reply(WsMessages.result(id, buildJsonObject {
                put("context", context.toHaJson())
                if (wantsResponse) put("response", Redaction.element(response ?: JsonObject(emptyMap())))
            }))
        },
        onFailure = { e ->
            val code = if (e is ServiceNotFoundException) "not_found" else "service_failed"
            reply(WsMessages.error(id, code, Redaction.string(e.message ?: "Service call failed")))
        },
    )
}

/**
 * Event types a non-admin may subscribe to. Everything else (service calls, state writes, custom events) reveals what
 * the admins do, so it needs an admin.
 */
internal val NON_ADMIN_EVENT_TYPES = setOf("state_changed", "automation_triggered")

private suspend fun DefaultWebSocketServerSession.subscribe(
    ctx: ServerContext,
    principal: Principal,
    id: Long,
    message: JsonObject,
    subscriptions: ConcurrentHashMap<Long, Job>,
) {
    val eventType = message.string("event_type")
    if (!principal.isAdmin && eventType != null && eventType !in NON_ADMIN_EVENT_TYPES) {
        reply(WsMessages.error(id, "unauthorized", "Admin access required for the event type $eventType"))
        return
    }
    if (!subscriptions.containsKey(id) && subscriptions.size >= MAX_SUBSCRIPTIONS_PER_CONNECTION) {
        reply(WsMessages.error(id, "too_many_subscriptions", "At most $MAX_SUBSCRIPTIONS_PER_CONNECTION subscriptions per connection"))
        return
    }
    // UNDISPATCHED: the subscription is live before the result goes out, so no event after the result is missed.
    val job = launch(start = CoroutineStart.UNDISPATCHED) {
        ctx.entities.bus.events.collect { event ->
            val allowed = principal.isAdmin || event.type in NON_ADMIN_EVENT_TYPES
            if (allowed && (eventType == null || event.type == eventType)) {
                val shown = when {
                    principal.isAdmin -> event
                    event.type == com.homecore.smarthome.entity.EventTypes.STATE_CHANGED -> sanitizeStateEvent(ctx, principal, event)
                    event.type == com.homecore.smarthome.entity.EventTypes.AUTOMATION_TRIGGERED -> redactAutomationEvent(ctx, principal, event)
                    else -> event
                }
                if (shown != null) reply(WsMessages.event(id, shown))
            }
        }
    }
    subscriptions.put(id, job)?.cancel()
    reply(WsMessages.result(id))
}

/** An `automation_triggered` event without its `source` (what fired it) when that names an entity the reader may not see; also no context user. */
internal fun redactAutomationEvent(ctx: ServerContext, principal: Principal, event: com.homecore.smarthome.entity.Event): com.homecore.smarthome.entity.Event {
    val source = (event.data["source"] as? JsonPrimitive)?.takeIf { it.isString }?.content
    val hidden = com.homecore.server.recorder.Logbook.mentionsHidden(source) { ctx.canSeeEntity(principal, it) }
    return event.copy(
        context = event.context.copy(userId = null),
        data = if (hidden) JsonObject(event.data + ("source" to JsonNull)) else event.data,
    )
}

/**
 * A `state_changed` event as [principal] may see it: location entities of other people (and zones) are coarsened, the
 * event time is rounded, and an event that changes nothing the reader may see (a hidden person moving around) is dropped.
 */
private fun sanitizeStateEvent(ctx: ServerContext, principal: Principal, event: com.homecore.smarthome.entity.Event): com.homecore.smarthome.entity.Event? {
    val entityId = (event.data["entity_id"] as? JsonPrimitive)?.content ?: return event
    if (ctx.canSeeEntity(principal, entityId)) return event
    fun clean(key: String): EntityState? {
        val raw = event.data[key] as? JsonObject ?: return null
        val st = runCatching { HomeCoreJson.decodeFromJsonElement(EntityState.serializer(), raw) }.getOrNull() ?: return null
        return ctx.visibleState(principal, st)
    }
    val old = clean("old_state")
    val new = clean("new_state")
    if (old != null && new != null && old.state == new.state && old.attributes == new.attributes) return null
    fun json(st: EntityState?): JsonElement = st?.let { HomeCoreJson.encodeToJsonElement(EntityState.serializer(), it) } ?: JsonNull
    return event.copy(
        timeFired = com.homecore.server.roundTime(event.timeFired),
        context = event.context.copy(userId = null, parentId = null),
        data = buildJsonObject {
            put("entity_id", entityId)
            put("old_state", json(old))
            put("new_state", json(new))
        },
    )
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

internal suspend fun DefaultWebSocketServerSession.reply(message: JsonObject) = send(text(message))

private fun text(message: JsonObject): Frame.Text = Frame.Text(HomeCoreJson.encodeToString(JsonElement.serializer(), message))

private fun parseObject(raw: String): JsonObject? =
    runCatching { HomeCoreJson.parseToJsonElement(raw) as? JsonObject }.getOrNull()

internal fun JsonObject.string(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

internal fun JsonObject.long(key: String): Long? = (this[key] as? JsonPrimitive)?.longOrNull

/** An object-valued field: absent or null gives an empty object, a non-object gives null (invalid). */
private fun objectField(message: JsonObject, key: String): JsonObject? = when (val value = message[key]) {
    null, JsonNull -> JsonObject(emptyMap())
    is JsonObject -> value
    else -> null
}
