package com.homecore.smarthome.automation

import com.homecore.smarthome.automation.helpers.HelperManager
import com.homecore.smarthome.entity.EntityRuntime
import com.homecore.smarthome.entity.ServiceTarget
import com.homecore.smarthome.storage.KeyValueStore
import com.homecore.smarthome.template.RenderInfo
import com.homecore.smarthome.template.TemplateLimits
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Phase 1 on top of the entity layer: automations, scripts, scenes, blueprints, helpers, templates, the `sun.sun`
 * entity and the generic `homeassistant.*` / `notify.*` services. One per hub (the app's Local Hub on the entity
 * layer, and the server). Everything persists through [store].
 */
class AutomationSystem(
    val runtime: EntityRuntime,
    store: KeyValueStore?,
    /** Location used when none was saved yet (e.g. from server environment variables). */
    defaultLocation: HomeLocation = HomeLocation(),
    log: (AutomationLog) -> Unit = {},
    /** `notify.notify` / `persistent_notification.create`: title (may be null) and message. */
    private val notify: (title: String?, message: String) -> Unit = { _, _ -> },
    templateLimits: TemplateLimits = TemplateLimits(),
) {
    val docs = JsonDocStore(store) { log(AutomationLog(AutomationLog.Level.WARNING, it)) }
    private val savedLocation = docs.readObject(KEY_CONFIG)?.let { runCatching { json.decodeFromJsonElement(HomeLocation.serializer(), it) }.getOrNull() }
    val env = AutomationEnv(runtime, mergeLocation(savedLocation, defaultLocation), log = log, templateLimits = templateLimits)
    val traces = TraceStore()
    val blueprints = BlueprintManager(docs)
    val automations = AutomationManager(env, docs, traces, blueprints)
    val scripts = ScriptManager(env, docs, traces, blueprints)
    val scenes = SceneManager(env, docs)
    val helpers = HelperManager(env, docs)
    val webhooks: WebhookRegistry get() = env.webhooks

    private var scope: CoroutineScope? = null
    private var sunJob: Job? = null

    /** Starts everything and fires `homecore_started` (start triggers). */
    suspend fun start(parent: CoroutineScope) {
        if (scope != null) return
        val sc = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext.job))
        scope = sc
        registerServices()
        helpers.start(sc)
        scenes.start()
        scripts.start(sc)
        automations.start(sc)
        sunJob = sc.launch { runSun() }
        runtime.bus.fire(LifecycleEvents.STARTED)
    }

    /** Fires `homecore_stop` (shutdown triggers), gives them a moment, then stops everything. */
    suspend fun stop() {
        val sc = scope ?: return
        runtime.bus.fire(LifecycleEvents.STOP)
        delay(50)
        automations.stop()
        scripts.stop()
        scenes.stop()
        helpers.stop()
        sunJob?.cancel()
        sc.coroutineContext.job.cancelAndJoin()
        runtime.states.remove("sun.sun")
        scope = null
    }

    val location get() = env.location

    /** Saves the home's location (sun triggers re-attach on the next reload). */
    suspend fun setLocation(l: HomeLocation) {
        env.setLocation(l)
        docs.writeObject(KEY_CONFIG, json.encodeToJsonElement(HomeLocation.serializer(), l).jsonObject)
        if (scope != null) {
            sunJob?.cancel()
            sunJob = scope?.launch { runSun() }
            automations.reload()
        }
    }

    /** Renders [template] against the current states (Developer Tools, `render_template`). */
    fun renderTemplate(template: String, variables: Map<String, Any?> = emptyMap()): RenderInfo =
        env.template(template).renderWithInfo(env, variables)

    // ------------------------------------------------------------------ sun.sun

    private suspend fun runSun() {
        while (true) {
            val loc = env.location.value
            if (!loc.hasCoordinates) { runtime.states.remove("sun.sun"); return }
            val now = env.now()
            val lat = loc.latitude!!
            val lon = loc.longitude!!
            val rising = SunCalc.next(now, lat, lon, env.timeZone, sunrise = true)
            val setting = SunCalc.next(now, lat, lon, env.timeZone, sunrise = false)
            val elevation = SunCalc.elevation(now, lat, lon)
            val above = elevation > -0.833
            runtime.states.set("sun.sun", if (above) "above_horizon" else "below_horizon", buildJsonObject {
                put("next_rising", rising?.toString())
                put("next_setting", setting?.toString())
                put("elevation", kotlin.math.round(elevation * 100) / 100)
                put("rising", SunCalc.elevation(now + 1.minutes, lat, lon) > elevation)
                put("friendly_name", "Sun")
            })
            val nextChange = listOfNotNull(rising, setting).minOrNull()
            val wait = nextChange?.let { it - now } ?: 10.minutes
            delay(minOf(wait.coerceAtLeast(Duration.ZERO) + 1.seconds, 10.minutes))
        }
    }

    // ------------------------------------------------------------------ generic services

    private fun registerServices() {
        val s = runtime.services
        for (service in listOf("turn_on", "turn_off", "toggle")) {
            if (s.has("homeassistant", service)) continue
            s.register("homeassistant", service) { call ->
                val ids = s.resolve(call.target, null)
                if (ids.isEmpty()) throw ConfigException("homeassistant.$service: no matching entities")
                var failure: Throwable? = null
                for ((domain, list) in ids.groupBy { it.substringBefore('.') }) {
                    val svc = if (domain in OFF_ON_ONLY && service == "toggle") "toggle" else service
                    if (!s.has(domain, svc)) continue
                    s.call(domain, svc, call.data, ServiceTarget(entityIds = list.toSet()), call.context).onFailure { if (failure == null) failure = it }
                }
                failure?.let { throw it }
            }
        }
        if (!s.has("homeassistant", "reload_all")) s.register("homeassistant", "reload_all") {
            automations.reload(); scripts.reload(); scenes.reload(); helpers.reload()
        }
        if (!s.has("notify", "notify")) s.register("notify", "notify") { call ->
            notify(call.data.str("title"), call.data.str("message") ?: throw ConfigException("message is required"))
        }
        if (!s.has("persistent_notification", "create")) s.register("persistent_notification", "create") { call ->
            notify(call.data.str("title"), call.data.str("message") ?: throw ConfigException("message is required"))
        }
    }

    companion object {
        const val KEY_CONFIG = "core.config"
        private val OFF_ON_ONLY = setOf("light", "switch", "fan", "input_boolean", "automation", "script", "climate", "media_player")
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

        /** Saved values win; [fallback] fills what was never saved. */
        private fun mergeLocation(saved: HomeLocation?, fallback: HomeLocation): HomeLocation = saved?.let {
            HomeLocation(it.latitude ?: fallback.latitude, it.longitude ?: fallback.longitude, it.elevation, it.timeZone ?: fallback.timeZone)
        } ?: fallback
    }
}
