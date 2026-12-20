package com.homecore.smarthome.automation

import com.homecore.smarthome.entity.EntityRuntime
import com.homecore.smarthome.entity.EntityState
import com.homecore.smarthome.template.Template
import com.homecore.smarthome.template.TemplateException
import com.homecore.smarthome.template.TemplateHost
import com.homecore.smarthome.template.TemplateLimits
import com.homecore.smarthome.template.jsonToValue
import com.homecore.smarthome.template.valueToJson
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.datetime.Instant
import kotlinx.datetime.TimeZone
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.time.Duration

/** Where the home is: needed by sun triggers/conditions and for local time. */
@Serializable
data class HomeLocation(
    val latitude: Double? = null,
    val longitude: Double? = null,
    val elevation: Double = 0.0,
    @SerialName("time_zone") val timeZone: String? = null,
) {
    val zone: TimeZone get() = timeZone?.let { runCatching { TimeZone.of(it) }.getOrNull() } ?: TimeZone.currentSystemDefault()
    val hasCoordinates: Boolean get() = latitude != null && longitude != null
}

/**
 * Everything automations, scripts, scenes and helpers share: the entity layer, the clock, the location, webhooks
 * and a log sink. Also the [TemplateHost] for templates.
 */
class AutomationEnv(
    val runtime: EntityRuntime,
    location: HomeLocation = HomeLocation(),
    val webhooks: WebhookRegistry = WebhookRegistry(),
    val log: (AutomationLog) -> Unit = {},
    val templateLimits: TemplateLimits = TemplateLimits(),
) : TemplateHost {
    private val _location = MutableStateFlow(location)
    val location: StateFlow<HomeLocation> = _location.asStateFlow()
    fun setLocation(l: HomeLocation) = _location.update { l }

    val states get() = runtime.states
    val bus get() = runtime.bus
    val services get() = runtime.services

    override fun state(entityId: String): EntityState? = runtime.states[entityId]
    override fun allStates(): Collection<EntityState> = runtime.states.states.value.values
    override fun now(): Instant = runtime.time.now()
    override val timeZone: TimeZone get() = _location.value.zone

    fun info(message: String) = log(AutomationLog(AutomationLog.Level.INFO, message))
    fun warn(message: String) = log(AutomationLog(AutomationLog.Level.WARNING, message))
    fun error(message: String) = log(AutomationLog(AutomationLog.Level.ERROR, message))

    // ------------------------------------------------------------------ rendering

    fun template(source: String) = Template(source, templateLimits)

    /** Renders every template string inside [e] (recursively), keeping types (`"{{ 3 }}"` → 3). */
    fun render(e: JsonElement, variables: Map<String, Any?>): JsonElement = when (e) {
        is JsonPrimitive -> if (e.isString && Template.isTemplate(e.content)) valueToJson(template(e.content).renderNative(this, variables)) else e
        is JsonArray -> JsonArray(e.map { render(it, variables) })
        is JsonObject -> JsonObject(e.mapValues { render(it.value, variables) })
    }

    fun renderString(s: String, variables: Map<String, Any?>): String =
        if (Template.isTemplate(s)) template(s).render(this, variables) else s

    fun renderBool(s: String, variables: Map<String, Any?>): Boolean =
        Template.resultAsBoolean(template(s).renderNative(this, variables))

    fun renderDuration(e: JsonElement?, variables: Map<String, Any?>): Duration? {
        e ?: return null
        val rendered = render(e, variables)
        return TimeSpec.parseDuration(rendered) ?: throw TemplateException("Invalid duration '$rendered'")
    }

    /** Renders a `variables:` mapping in order; each value sees the ones before it. */
    fun renderVariables(vars: JsonObject, base: Map<String, Any?>): Map<String, Any?> {
        val out = LinkedHashMap(base)
        val added = LinkedHashMap<String, Any?>()
        for ((k, v) in vars) {
            val value = jsonToValue(render(v, out))
            out[k] = value
            added[k] = value
        }
        return added
    }
}

/** A message from the automation runtime (the hub logs it; tests can collect it). */
data class AutomationLog(val level: Level, val message: String) {
    enum class Level { INFO, WARNING, ERROR }
}

/** Webhook triggers register here; the server's `/api/webhook/{id}` dispatches to them. */
class WebhookRegistry {
    data class Request(
        val method: String,
        val json: JsonElement? = null,
        val data: Map<String, String> = emptyMap(),
        val query: Map<String, String> = emptyMap(),
        val isLocal: Boolean = true,
    )

    private class Handler(val methods: Set<String>, val localOnly: Boolean, val handle: suspend (Request) -> Unit)

    private val handlers = MutableStateFlow<Map<String, List<Handler>>>(emptyMap())

    val ids: Set<String> get() = handlers.value.keys

    /** Returns the unregister function. */
    fun register(webhookId: String, methods: Set<String>, localOnly: Boolean, handle: suspend (Request) -> Unit): () -> Unit {
        val h = Handler(methods, localOnly, handle)
        handlers.update { it + (webhookId to ((it[webhookId] ?: emptyList()) + h)) }
        return { handlers.update { m -> val left = (m[webhookId] ?: emptyList()) - h; if (left.isEmpty()) m - webhookId else m + (webhookId to left) } }
    }

    /** Dispatches [request]; false when no trigger listens on [webhookId] for that method / origin. */
    suspend fun handle(webhookId: String, request: Request): Boolean {
        val matching = handlers.value[webhookId].orEmpty().filter { request.method.uppercase() in it.methods && (request.isLocal || !it.localOnly) }
        matching.forEach { it.handle(request) }
        return matching.isNotEmpty()
    }
}
