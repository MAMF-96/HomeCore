package com.homecore.server.api

import com.homecore.server.ServerContext
import com.homecore.server.auth.Principal
import com.homecore.smarthome.automation.AutomationSystem
import com.homecore.smarthome.automation.ConfigException
import com.homecore.smarthome.automation.HomeLocation
import com.homecore.smarthome.automation.WebhookRegistry
import com.homecore.smarthome.template.TemplateException
import com.homecore.smarthome.template.jsonToValue
import com.homecore.smarthome.template.valueToJson
import com.homecore.smarthome.yaml.Yaml
import com.homecore.smarthome.yaml.YamlException
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.plugins.origin
import io.ktor.server.request.contentType
import io.ktor.http.parseUrlEncodedParameters
import io.ktor.server.auth.principal
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.Routing
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.head
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import io.ktor.server.websocket.DefaultWebSocketServerSession
import kotlinx.coroutines.CancellationException
import java.net.InetAddress
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put

/**
 * WebSocket and REST API of the automation engine ([AutomationSystem]): automation / script / scene configs,
 * traces, blueprints, helpers, `render_template` and the home location. Reads are open to every user, except the
 * configs and traces (they show the actions, templates and data of the home); everything that changes configuration
 * (and `render_template`, as in HA) needs an admin.
 */
object AutomationApi {
    /** Commands that read only. */
    private val READ_COMMANDS = setOf(
        "config/automation/list", "config/script/list", "config/scene/list", "scene/capture",
        "blueprint/list", "homecore/automation/location",
    )

    /** Reads of configs and traces: admin only (what they show can hold secrets; traces are redacted as well). */
    private val ADMIN_READ_COMMANDS = setOf(
        "automation/config", "config/automation/config/get",
        "trace/list", "trace/get", "automation/trace/list", "automation/trace/get",
        "script/config", "config/script/config/get",
        "config/scene/config/get",
    )

    private val WRITE_COMMANDS = setOf(
        "config/automation/config/set", "config/automation/config/delete", "automation/reload",
        "config/script/config/set", "config/script/config/delete", "script/reload",
        "config/scene/config/set", "config/scene/config/delete", "scene/reload",
        "blueprint/import", "blueprint/save", "blueprint/delete",
        "config/core/update",
    )

    /**
     * Renders a template without changing anything: open to every user (the cards of a dashboard render their markdown
     * through it), limited to [RENDER_PER_SECOND] per connection, and run in the same sandbox as the automations.
     */
    const val RENDER_PER_SECOND = 10
    const val RENDER_COMMAND = "render_template"

    private val HELPER_OPS = setOf("list", "create", "update", "delete")

    /** True for every command type this API answers (helpers included, given the running [system]). */
    fun handles(type: String, system: AutomationSystem?): Boolean =
        type in READ_COMMANDS || type == RENDER_COMMAND || type in ADMIN_READ_COMMANDS || type in WRITE_COMMANDS || helperCommand(type, system) != null

    fun isAdminOnly(type: String): Boolean =
        type in WRITE_COMMANDS || type in ADMIN_READ_COMMANDS ||
            (type !in READ_COMMANDS && type.substringAfter('/', "") in HELPER_OPS - "list")

    private fun helperCommand(type: String, system: AutomationSystem?): Pair<String, String>? {
        val helperType = type.substringBefore('/')
        val op = type.substringAfter('/', "")
        if (op !in HELPER_OPS) return null
        val types = system?.helpers?.types?.keys ?: DEFAULT_HELPER_TYPES
        return if (helperType in types) helperType to op else null
    }

    /** Helper types when no system runs (so the commands answer `not_supported`, not `unknown_command`). */
    private val DEFAULT_HELPER_TYPES = setOf(
        "input_boolean", "input_number", "input_select", "input_text", "input_datetime", "input_button",
        "counter", "timer", "schedule", "template", "utility_meter", "derivative", "min_max", "threshold",
    )

    /** What a non-admin reader may see: [canSee] decides whether an entity shows at all, [view] is the state as they see it. */
    class Reader(val canSee: (String) -> Boolean, val view: (com.homecore.smarthome.entity.EntityState) -> com.homecore.smarthome.entity.EntityState?)

    /** Runs one command and returns the result value; throws [ApiError] / config exceptions on failure. */
    suspend fun run(sys: AutomationSystem, type: String, m: JsonObject, reader: Reader? = null): JsonElement {
        helperCommand(type, sys)?.let { (helperType, op) -> return helper(sys, helperType, op, m) }
        return when (type) {
            "automation/config" -> {
                val entityId = m.req("entity_id")
                val inst = sys.automations.byEntity(entityId) ?: throw ApiError("not_found", "Entity not found")
                buildJsonObject { put("config", inst.raw) }
            }
            "config/automation/config/get" -> sys.automations.config(m.req("automation_id")) ?: throw ApiError("not_found", "Automation not found")
            "config/automation/config/set" -> {
                val id = m.req("automation_id")
                sys.automations.save(id, configOf(m))
                buildJsonObject { put("result", "ok"); put("entity_id", sys.automations.instance(id)?.entityId) }
            }
            "config/automation/config/delete" -> { sys.automations.delete(m.req("automation_id")); ok() }
            "config/automation/list" -> JsonArray(sys.automations.instances.value.values.map { inst ->
                val s = sys.runtime.states[inst.entityId]
                buildJsonObject {
                    put("id", inst.id)
                    put("entity_id", inst.entityId)
                    put("alias", inst.config?.alias?.let(::JsonPrimitive) ?: inst.raw["alias"] ?: JsonNull)
                    put("source", inst.source)
                    put("state", s?.state)
                    put("last_triggered", s?.attributes?.get("last_triggered") ?: JsonNull)
                    put("error", inst.error)
                }
            })
            "automation/reload" -> { sys.automations.reload(); ok() }

            "trace/list", "automation/trace/list" -> {
                val domain = m.str("domain") ?: if (type.startsWith("automation/")) "automation" else null
                Redaction.element(JsonArray(sys.traces.list(domain, m.str("item_id")).map { it.summary() }))
            }
            "trace/get", "automation/trace/get" -> {
                val domain = m.str("domain") ?: "automation"
                Redaction.element(sys.traces.get(domain, m.req("item_id"), m.req("run_id"))?.full() ?: throw ApiError("not_found", "Trace not found"))
            }

            "script/config" -> {
                val inst = sys.scripts.byEntity(m.req("entity_id")) ?: throw ApiError("not_found", "Entity not found")
                buildJsonObject { put("config", JsonObject(inst.raw - "id")) }
            }
            "config/script/config/get" -> sys.scripts.config(m.req("script_id")) ?: throw ApiError("not_found", "Script not found")
            "config/script/config/set" -> { sys.scripts.save(m.req("script_id"), configOf(m)); ok() }
            "config/script/config/delete" -> { sys.scripts.delete(m.req("script_id")); ok() }
            "config/script/list" -> JsonArray(sys.scripts.instances.value.values.map { inst ->
                buildJsonObject {
                    put("id", inst.id)
                    put("entity_id", inst.entityId)
                    put("alias", inst.config?.alias?.let(::JsonPrimitive) ?: inst.raw["alias"] ?: JsonNull)
                    put("state", sys.runtime.states[inst.entityId]?.state)
                    put("error", inst.error)
                }
            })
            "script/reload" -> { sys.scripts.reload(); ok() }

            "config/scene/config/get" -> sys.scenes.config(m.req("scene_id")) ?: throw ApiError("not_found", "Scene not found")
            "config/scene/config/set" -> { sys.scenes.save(m.req("scene_id"), configOf(m)); ok() }
            "config/scene/config/delete" -> { sys.scenes.delete(m.req("scene_id")); ok() }
            "config/scene/list" -> JsonArray(sys.scenes.configs().map { c ->
                val id = (c["id"] as? JsonPrimitive)?.content.orEmpty()
                buildJsonObject { put("id", id); put("entity_id", sys.scenes.entityIdOf(id)); put("name", c["name"] ?: JsonNull) }
            })
            "scene/reload" -> { sys.scenes.reload(); ok() }
            "scene/capture" -> {
                val ids = (m["entity_ids"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content }
                    ?: throw ApiError("invalid_format", "entity_ids is required")
                // A non-admin captures only what they may see, in the form they see it (no hidden person or tracker).
                sys.scenes.capture(if (reader == null) ids else ids.filter { reader.canSee(it) })
            }

            "blueprint/list" -> {
                val domain = m.str("domain")
                JsonObject(sys.blueprints.list(domain).associate { it.path to sys.blueprints.summary(it) })
            }
            "blueprint/import" -> {
                val text = m.str("yaml") ?: m.str("source") ?: throw ApiError("invalid_format", "yaml is required (URL import is not supported)")
                val bp = sys.blueprints.import(text, m.str("path"), (m["overwrite"] as? JsonPrimitive)?.booleanOrNull ?: false)
                sys.blueprints.summary(bp)
            }
            "blueprint/save" -> {
                val raw = m.str("yaml")?.let { Yaml.parse(it) as? JsonObject } ?: (m["blueprint"] as? JsonObject)
                    ?: throw ApiError("invalid_format", "yaml is required")
                val bp = sys.blueprints.save(raw, m.str("path"), (m["allow_override"] as? JsonPrimitive)?.booleanOrNull ?: false)
                sys.blueprints.summary(bp)
            }
            "blueprint/delete" -> {
                val path = m.req("path")
                val inUse = (sys.automations.configs() + sys.scripts.configs()).any { c ->
                    ((c["use_blueprint"] as? JsonObject)?.get("path") as? JsonPrimitive)?.content == path
                }
                sys.blueprints.delete(path, inUse)
                ok()
            }

            "render_template" -> {
                val template = m.req("template")
                val vars = (m["variables"] as? JsonObject)?.mapValues { jsonToValue(it.value) }.orEmpty()
                val info = if (reader == null) sys.renderTemplate(template, vars) else sys.renderTemplate(template, vars) { reader.view(it) }
                buildJsonObject {
                    put("result", valueToJson(info.value))
                    put("listeners", buildJsonObject {
                        put("all", info.allStates)
                        put("entities", JsonArray(info.entities.sorted().map(::JsonPrimitive)))
                        put("domains", JsonArray(info.domains.sorted().map(::JsonPrimitive)))
                        put("time", info.usesNow)
                    })
                }
            }
            "homecore/automation/location" -> locationJson(sys.location.value)
            "config/core/update" -> {
                val cur = sys.location.value
                fun num(k: String, range: ClosedFloatingPointRange<Double>): Double? = m[k]?.let { e ->
                    ((e as? JsonPrimitive)?.doubleOrNull ?: throw ApiError("invalid_format", "$k must be a number")).also {
                        if (it !in range) throw ApiError("invalid_format", "$k is out of range")
                    }
                }
                val zone = m.str("time_zone")?.also { z ->
                    if (runCatching { kotlinx.datetime.TimeZone.of(z) }.isFailure) throw ApiError("invalid_format", "Unknown time_zone")
                }
                val next = HomeLocation(
                    latitude = num("latitude", -90.0..90.0) ?: cur.latitude,
                    longitude = num("longitude", -180.0..180.0) ?: cur.longitude,
                    elevation = num("elevation", -1000.0..10000.0) ?: cur.elevation,
                    timeZone = zone ?: cur.timeZone,
                )
                sys.setLocation(next)
                locationJson(next)
            }
            else -> throw ApiError("unknown_command", "Unknown command")
        }
    }

    private suspend fun helper(sys: AutomationSystem, type: String, op: String, m: JsonObject): JsonElement = when (op) {
        "list" -> JsonArray(sys.helpers.list(type))
        "create" -> sys.helpers.create(type, JsonObject(m - setOf("id", "type")))
        "update" -> sys.helpers.update(type, m.req("${type}_id"), JsonObject(m - setOf("id", "type", "${type}_id")))
        "delete" -> { sys.helpers.delete(type, m.req("${type}_id")); JsonNull }
        else -> throw ApiError("unknown_command", "Unknown command")
    }

    private fun configOf(m: JsonObject): JsonObject = when (val c = m["config"]) {
        is JsonObject -> c
        is JsonPrimitive -> if (c.isString) (Yaml.parse(c.content) as? JsonObject ?: throw ApiError("invalid_format", "config must be a mapping"))
        else throw ApiError("invalid_format", "config must be an object")
        else -> throw ApiError("invalid_format", "config is required")
    }

    private fun locationJson(l: HomeLocation) = buildJsonObject {
        put("latitude", l.latitude); put("longitude", l.longitude); put("elevation", l.elevation); put("time_zone", l.zone.id)
    }

    private fun ok() = buildJsonObject { put("result", "ok") }

    /** Maps engine exceptions to (code, message). */
    fun errorOf(e: Throwable): Pair<String, String> = when (e) {
        is ApiError -> e.code to (e.message ?: e.code)
        is ConfigException -> (if (e.message?.contains("not found") == true) "not_found" else "invalid_format") to (e.message ?: "Invalid configuration")
        is YamlException -> "invalid_format" to (e.message ?: "Invalid YAML")
        is TemplateException -> "template_error" to (e.message ?: "Template error")
        is IllegalArgumentException -> "invalid_format" to (e.message ?: "Invalid request")
        else -> "unknown_error" to (e.message ?: "Error")
    }
}

/** An API-level failure with an HA error code. */
class ApiError(val code: String, message: String) : Exception(message)

private fun JsonObject.str(k: String) = (this[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
private fun JsonObject.req(k: String) = str(k)?.takeIf { it.isNotBlank() } ?: throw ApiError("invalid_format", "$k is required")

/** Token bucket of one connection ([AutomationApi.RENDER_PER_SECOND] renders a second, bursts of the same size). */
internal class RenderBucket(private val perSecond: Int = AutomationApi.RENDER_PER_SECOND) {
    private var tokens = perSecond.toDouble()
    private var last = System.nanoTime()

    @Synchronized
    fun tryTake(now: Long = System.nanoTime()): Boolean {
        tokens = minOf(perSecond.toDouble(), tokens + (now - last) / 1e9 * perSecond)
        last = now
        if (tokens < 1.0) return false
        tokens -= 1.0
        return true
    }
}

/** One bucket per WebSocket session (a connection); dropped with the session. */
private val renderBuckets = java.util.Collections.synchronizedMap(java.util.WeakHashMap<DefaultWebSocketServerSession, RenderBucket>())

/** WebSocket side: answers an automation command, enforcing admin for writes. False when [type] is not ours. */
internal suspend fun DefaultWebSocketServerSession.handleAutomationCommand(
    ctx: ServerContext,
    principal: Principal,
    id: Long,
    type: String,
    message: JsonObject,
): Boolean {
    val sys = ctx.automation
    if (!AutomationApi.handles(type, sys)) return false
    if (AutomationApi.isAdminOnly(type) && !principal.isAdmin) {
        reply(WsMessages.error(id, "unauthorized", "Admin access required"))
        return true
    }
    if (type == AutomationApi.RENDER_COMMAND && !principal.isAdmin) {
        val bucket = renderBuckets.getOrPut(this) { RenderBucket() }
        if (!bucket.tryTake()) {
            reply(WsMessages.error(id, "rate_limited", "Too many template renders; slow down"))
            return true
        }
    }
    if (sys == null) {
        reply(WsMessages.error(id, "not_supported", "Automations are not available on this server"))
        return true
    }
    try {
        val reader = if (principal.isAdmin) null else AutomationApi.Reader({ ctx.canSeeEntity(principal, it) && it.substringBefore('.') != "zone" }, { ctx.visibleState(principal, it) })
        reply(WsMessages.result(id, AutomationApi.run(sys, type, message, reader)))
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        val (code, msg) = AutomationApi.errorOf(e)
        reply(WsMessages.error(id, code, msg))
    }
    return true
}

/**
 * HA REST config endpoints (`/api/config/{automation,script,scene}/config/{id}`: GET, POST = save, DELETE), inside the
 * authenticated `/api` route. Writes need an admin.
 */
internal fun Route.automationConfigRoutes(ctx: ServerContext) {
    for (kind in listOf("automation", "script", "scene")) {
        route("/config/$kind/config/{id}") {
            get { configCall(ctx, kind, "get", admin = true) }
            post { configCall(ctx, kind, "set", admin = true) }
            delete { configCall(ctx, kind, "delete", admin = true) }
        }
    }
}

private suspend fun RoutingContext.configCall(ctx: ServerContext, kind: String, op: String, admin: Boolean) {
    val sys = ctx.automation ?: return call.respondJson(HttpStatusCode.NotFound, buildJsonObject { put("message", "Automations are not available.") })
    if (admin && call.principal<Principal>()?.isAdmin != true) {
        return call.respondJson(HttpStatusCode.Forbidden, buildJsonObject { put("message", "Admin only.") })
    }
    val itemId = call.parameters["id"].orEmpty()
    val msg = buildJsonObject {
        put("${kind}_id", itemId)
        if (op == "set") {
            val text = call.receiveLimitedText()
                ?: return call.respondJson(HttpStatusCode.PayloadTooLarge, buildJsonObject { put("message", "Request body too large.") })
            val body = runCatching { HomeCoreJson.parseToJsonElement(text) as? JsonObject }.getOrNull()
                ?: return call.respondJson(HttpStatusCode.BadRequest, buildJsonObject { put("message", "Body must be a JSON object.") })
            put("config", body)
        }
    }
    try {
        val result = AutomationApi.run(sys, "config/$kind/config/$op", msg)
        call.respondJson(HttpStatusCode.OK, if (op == "get") result else buildJsonObject { put("result", "ok") })
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        val (code, message) = AutomationApi.errorOf(e)
        val status = if (code == "not_found") HttpStatusCode.NotFound else HttpStatusCode.BadRequest
        call.respondJson(status, buildJsonObject { put("message", Redaction.string(message)) })
    }
}

/**
 * `/api/webhook/{webhook_id}` (no authentication, like HA): feeds webhook triggers. Rate limited per client; the
 * answer is always 200 with an empty body so ids cannot be probed. Requests from outside the LAN only reach
 * triggers with `local_only: false`.
 */
fun Routing.webhookRoutes(ctx: ServerContext) {
    route("/api/webhook/{webhook_id}") {
        for (method in listOf("GET", "HEAD", "POST", "PUT")) {
            handle(ctx, method)
        }
    }
}

private fun Route.handle(ctx: ServerContext, method: String) {
    val body: suspend RoutingContext.() -> Unit = {
        val client = call.clientAddress(ctx.trustedProxies)
        if (!ctx.webhookLimiter.tryAcquire(client)) {
            call.respondJson(HttpStatusCode.TooManyRequests, buildJsonObject { put("message", "Too many requests.") })
        } else {
            val sys = ctx.automation
            if (sys != null) {
                val text = if (method == "POST" || method == "PUT") call.receiveLimitedText() else ""
                if (text == null) {
                    call.respondJson(HttpStatusCode.PayloadTooLarge, buildJsonObject { put("message", "Request body too large.") })
                } else {
                    // Separate from the rate-limit key: only a LAN client (or a direct LAN peer) is local.
                    val local = ClientAddress.isLocal(call.request.origin.remoteHost, call.request.headers["X-Forwarded-For"], ctx.trustedProxies)
                    dispatchWebhook(sys, method, text, local)
                }
            }
            if (!call.response.isCommitted) call.respond(HttpStatusCode.OK, "")
        }
    }
    when (method) {
        "GET" -> get(body)
        "HEAD" -> head(body)
        "POST" -> post(body)
        "PUT" -> put(body)
    }
}

private suspend fun RoutingContext.dispatchWebhook(sys: AutomationSystem, method: String, text: String, local: Boolean) {
    val isJson = call.request.contentType().match(ContentType.Application.Json)
    val json = if (isJson && text.isNotBlank()) runCatching { HomeCoreJson.parseToJsonElement(text) }.getOrNull() else null
    val form = if (!isJson && text.isNotBlank()) {
        runCatching { text.parseUrlEncodedParameters().entries().associate { it.key to it.value.firstOrNull().orEmpty() } }.getOrDefault(emptyMap())
    } else emptyMap()
    val query = call.request.queryParameters.entries().associate { it.key to it.value.firstOrNull().orEmpty() }
    val request = WebhookRegistry.Request(method, json, form, query, isLocal = local)
    try {
        sys.webhooks.handle(call.parameters["webhook_id"].orEmpty(), request)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        // A failing trigger is not the caller's business: the answer stays 200 with an empty body.
    }
}

/** Loopback, private (RFC 1918 / ULA) and link-local addresses count as local for `local_only` webhooks. */
internal fun isLanAddress(address: String): Boolean = runCatching {
    if (address.equals("localhost", ignoreCase = true)) return true
    if (!Regex("^[0-9A-Fa-f:.]+$").matches(address)) return false
    val a = InetAddress.getByName(address)
    a.isLoopbackAddress || a.isSiteLocalAddress || a.isLinkLocalAddress ||
        (a is java.net.Inet6Address && (a.address[0].toInt() and 0xFE) == 0xFC)
}.getOrDefault(false)
