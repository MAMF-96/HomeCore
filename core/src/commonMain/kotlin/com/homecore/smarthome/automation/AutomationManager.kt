package com.homecore.smarthome.automation

import com.homecore.smarthome.entity.Context
import com.homecore.smarthome.entity.EventTypes
import com.homecore.smarthome.entity.ServiceCall
import com.homecore.smarthome.entity.States
import com.homecore.smarthome.entity.newContextId
import com.homecore.smarthome.template.TemplateException
import com.homecore.smarthome.template.TemplateState
import com.homecore.smarthome.template.jsonToValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.Instant
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.time.Duration.Companion.seconds

/**
 * `automation.*` entities: stores the configs (HA JSON, also YAML via the API), attaches triggers, checks
 * conditions and runs actions with the configured mode, keeping the last runs' traces. Configs come from the user
 * (stored under [KEY]) or from external sources ([setExternal]: the app's migrated legacy rules), which are
 * read-only through [save]/[delete].
 */
class AutomationManager(
    private val env: AutomationEnv,
    private val docs: JsonDocStore,
    private val traces: TraceStore,
    private val blueprints: BlueprintManager,
) {
    /** One loaded automation. */
    inner class Instance(
        val id: String,
        val entityId: String,
        val raw: JsonObject,
        val source: String,
        val config: AutomationConfig?,
        val error: String?,
    ) {
        @kotlin.concurrent.Volatile var enabled: Boolean = false
        @kotlin.concurrent.Volatile var lastTriggered: Instant? = null
        var triggerJob: Job? = null
        var controller: RunController? = null
    }

    private val user = MutableStateFlow(docs.readList(KEY))
    private val external = MutableStateFlow<Map<String, List<JsonObject>>>(emptyMap())
    /** Desired enabled state of the automations of each external source (the app's legacy rules). Under [lock]. */
    private val externalEnabled = HashMap<String, Map<String, Boolean>>()
    private val _instances = MutableStateFlow<Map<String, Instance>>(emptyMap())
    val instances: StateFlow<Map<String, Instance>> = _instances.asStateFlow()

    /**
     * Per-automation state kept across restarts (`on`, `last_triggered`). An immutable snapshot in a StateFlow, so
     * any thread can update it; a writer persists the latest one after the changes settle (see [start]).
     */
    private val restored = MutableStateFlow<Map<String, JsonObject>>(
        (docs.readObject(KEY_STATE) ?: JsonObject(emptyMap()))
            .mapNotNull { (k, v) -> (v as? JsonObject)?.let { k to it } }.toMap(),
    )
    private val lock = Mutex()
    private var scope: CoroutineScope? = null
    private val triggers = TriggerEngine(env)
    private val checker = ConditionChecker(env)

    // ------------------------------------------------------------------ lifecycle

    suspend fun start(parent: CoroutineScope) {
        lock.withLock {
            if (scope != null) return
            val sc = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext.job))
            scope = sc
            // Writes the state once changes settle, not on every trigger. The first value is what was read: skipped.
            sc.launch { restored.drop(1).debounce(STATE_WRITE_DELAY).collect { docs.writeObject(KEY_STATE, JsonObject(it)) } }
            registerServices()
            syncLocked()
        }
    }

    suspend fun stop() = lock.withLock {
        _instances.value.values.forEach { detach(it); env.states.remove(it.entityId) }
        _instances.value = emptyMap()
        scope?.coroutineContext?.job?.cancelAndJoin()
        scope = null
        docs.writeObject(KEY_STATE, JsonObject(restored.value))
    }

    /**
     * Re-reads the stored configs and re-attaches every automation (HA `automation.reload`). The previous instances
     * stay in place until the new ones replace them, so removals and last-triggered times are not lost.
     */
    suspend fun reload() = lock.withLock {
        user.value = docs.readList(KEY)
        syncLocked(force = true)
    }

    // ------------------------------------------------------------------ config CRUD

    /** Every config: user ones first, then external sources. */
    fun configs(): List<JsonObject> = user.value + external.value.values.flatten()

    fun config(id: String): JsonObject? = configs().firstOrNull { it.str("id") == id }

    fun sourceOf(id: String): String? = when {
        user.value.any { it.str("id") == id } -> SOURCE_USER
        else -> external.value.entries.firstOrNull { (_, l) -> l.any { it.str("id") == id } }?.key
    }

    /** Validates [raw] (blueprints resolved), stores it under [id] and (re)loads that automation. */
    suspend fun save(id: String, raw: JsonObject): AutomationConfig {
        val withId = JsonObject(raw + ("id" to JsonPrimitive(id)))
        val parsed = ConfigParser.automation(blueprints.resolve(withId))
        lock.withLock {
            val src = sourceOf(id)
            if (src != null && src != SOURCE_USER) throw ConfigException("Automation '$id' is managed by $src")
            user.update { l -> if (l.any { it.str("id") == id }) l.map { if (it.str("id") == id) withId else it } else l + withId }
            docs.writeList(KEY, user.value)
            syncLocked()
        }
        return parsed
    }

    suspend fun delete(id: String) = lock.withLock {
        val src = sourceOf(id) ?: throw ConfigException("Automation '$id' not found")
        if (src != SOURCE_USER) throw ConfigException("Automation '$id' is managed by $src")
        user.update { l -> l.filterNot { it.str("id") == id } }
        docs.writeList(KEY, user.value)
        syncLocked()
    }

    /** Replaces the automations of an external [source] (each config needs an `id`). Unchanged ones keep running. */
    suspend fun setExternal(source: String, configs: List<JsonObject>, enabled: Map<String, Boolean> = emptyMap()) = lock.withLock {
        if (external.value[source] == configs && (externalEnabled[source] ?: emptyMap()) == enabled) return@withLock
        external.update { it + (source to configs) }
        externalEnabled[source] = enabled
        syncLocked()
    }

    fun instance(id: String): Instance? = _instances.value[id]
    fun byEntity(entityId: String): Instance? = _instances.value.values.firstOrNull { it.entityId == entityId }

    // ------------------------------------------------------------------ actions on automations

    /** HA `automation.trigger`: runs the actions (conditions skipped unless [skipCondition] is false). */
    suspend fun trigger(id: String, variables: Map<String, Any?> = emptyMap(), skipCondition: Boolean = true): Boolean {
        val inst = _instances.value[id] ?: return false
        if (inst.config == null) return false
        handleTrigger(inst, mapOf("platform" to null, "description" to "manual"), -1, variables, skipCondition, checkEnabled = false)
        return true
    }

    suspend fun setEnabled(id: String, on: Boolean, stopActions: Boolean = true) {
        val inst = _instances.value[id] ?: return
        lock.withLock {
            if (inst.config == null || inst.enabled == on) return@withLock
            setEnabledLocked(inst, on, stopActions)
        }
    }

    /** Under [lock]: attaches or detaches [inst] and publishes the change. */
    private fun setEnabledLocked(inst: Instance, on: Boolean, stopActions: Boolean) {
        inst.enabled = on
        if (on) attach(inst) else {
            inst.triggerJob?.cancel(); inst.triggerJob = null
            if (stopActions) inst.controller?.cancelAll()
        }
        persistState(inst)
        publish(inst)
    }

    // ------------------------------------------------------------------ internals

    /**
     * Brings instances in line with the configs: unchanged ones stay attached, changed/new ones are (re)created. With
     * [force] every automation is re-created (reload).
     */
    private fun syncLocked(force: Boolean = false) {
        val sc = scope ?: return
        val wanted = LinkedHashMap<String, Pair<JsonObject, String>>()
        user.value.forEach { c -> c.str("id")?.let { wanted.getOrPut(it) { c to SOURCE_USER } } }
        external.value.forEach { (src, l) -> l.forEach { c -> c.str("id")?.let { wanted.getOrPut(it) { c to src } } } }
        val current = _instances.value
        val next = LinkedHashMap<String, Instance>()
        for ((id, old) in current) if (id !in wanted) {
            detach(old)
            env.states.remove(old.entityId)
            env.runtime.registries.removeEntity(old.entityId)
            restored.update { it - id }
        }
        for ((id, pair) in wanted) {
            val (raw, src) = pair
            val old = current[id]
            if (!force && old != null && old.raw == raw && old.source == src) {
                desiredEnabled(id, src)?.let { if (old.config != null && it != old.enabled) setEnabledLocked(old, it, stopActions = false) }
                next[id] = old
                continue
            }
            old?.let { detach(it) }
            next[id] = create(id, raw, src, old, sc)
        }
        _instances.value = next
    }

    /** The enabled state an external source wants for [id], or null (user automations keep their own). */
    private fun desiredEnabled(id: String, src: String): Boolean? =
        if (src == SOURCE_USER) null else externalEnabled[src]?.get(id)

    private fun create(id: String, raw: JsonObject, src: String, old: Instance?, sc: CoroutineScope): Instance {
        val (config, error) = try {
            ConfigParser.automation(blueprints.resolve(raw), id) to null
        } catch (e: ConfigException) {
            null to (e.message ?: "Invalid configuration")
        } catch (e: TemplateException) {
            null to (e.message ?: "Invalid template")
        }
        val alias = config?.alias ?: raw.str("alias") ?: id
        val entityId = env.runtime.registries.getOrCreateEntity("automation", "automation", id, alias) { it.copy(originalName = alias) }.entityId
        val inst = Instance(id, entityId, raw, src, config, error)
        val saved = restored.value[id]
        inst.lastTriggered = old?.lastTriggered ?: (saved?.get("last_triggered") as? JsonPrimitive)?.content?.let { runCatching { Instant.parse(it) }.getOrNull() }
        if (config != null) {
            inst.controller = RunController(sc, config.mode, config.max) { publish(inst) }
            // The enabled state is decided before the triggers attach, so a disabled automation never fires.
            inst.enabled = when {
                desiredEnabled(id, src) != null -> desiredEnabled(id, src) == true
                old != null && old.config != null -> old.enabled
                config.initialState != null -> config.initialState
                saved != null -> (saved["on"] as? JsonPrimitive)?.booleanOrNull ?: true
                else -> true
            }
            if (inst.enabled) attach(inst)
        } else {
            env.error("Automation '$alias' is invalid: $error")
        }
        publish(inst)
        return inst
    }

    private fun attach(inst: Instance) {
        val sc = scope ?: return
        val config = inst.config ?: return
        val base = try {
            config.triggerVariables?.let { env.renderVariables(it, emptyMap()) } ?: emptyMap()
        } catch (e: TemplateException) {
            env.error("Automation '${config.alias}' trigger_variables: ${e.message}"); emptyMap()
        }
        inst.triggerJob?.cancel()
        inst.triggerJob = triggers.attachAll(sc, config.triggers, base) { data ->
            val idx = (data["idx"] as? String)?.toIntOrNull() ?: 0
            handleTrigger(inst, data, idx, base, skipCondition = false, checkEnabled = true)
        }
    }

    private fun detach(inst: Instance) {
        inst.triggerJob?.cancel()
        inst.triggerJob = null
        inst.controller?.cancelAll()
    }

    private suspend fun handleTrigger(inst: Instance, triggerData: Map<String, Any?>, idx: Int, base: Map<String, Any?>, skipCondition: Boolean, checkEnabled: Boolean) {
        val config = inst.config ?: return
        if (checkEnabled && !inst.enabled) return
        val controller = inst.controller ?: return
        val now = env.now()
        val context = Context()
        val trace = RunTrace("automation", inst.id, newContextId().take(16), context, inst.raw, triggerData["description"] as? String, now)
        traces.add(trace)
        val vars = LinkedHashMap<String, Any?>(base)
        env.state(inst.entityId)?.let { vars["this"] = TemplateState(it, env.timeZone) }
        vars["trigger"] = triggerData
        try {
            config.triggers.getOrNull(idx)?.variables?.takeIf { idx >= 0 }?.let { vars += env.renderVariables(it, vars) }
            config.variables?.let { vars += env.renderVariables(it, vars) }
        } catch (e: TemplateException) {
            trace.finish(env.now(), ScriptExecution.ERROR, e.message)
            env.error("Automation '${config.alias}': ${e.message}")
            return
        }
        trace.step(if (idx >= 0) "trigger/$idx" else "trigger", now, changedVariables = vars.filterKeys { it != "this" })
        if (!skipCondition && !checker.all(config.conditions, vars, trace, "condition")) {
            trace.finish(env.now(), ScriptExecution.FAILED_CONDITIONS)
            return
        }
        val (outcome, job) = controller.start {
            val executor = ScriptExecutor(env, trace, context)
            try {
                executor.run(config.actions, VarScope(initial = vars), "action")
                trace.finish(env.now(), ScriptExecution.FINISHED)
            } catch (e: CancellationException) {
                trace.finish(env.now(), ScriptExecution.CANCELLED)
                throw e
            } catch (e: StopRun) {
                trace.finish(env.now(), if (e.error) ScriptExecution.ABORTED else ScriptExecution.FINISHED, if (e.error) e.reason else null)
                if (e.error) env.warn("Automation '${config.alias}' stopped: ${e.reason}")
            } catch (e: ActionFailed) {
                trace.finish(env.now(), ScriptExecution.ERROR, e.message)
                env.error("Automation '${config.alias}': ${e.message}")
            } catch (e: Exception) {
                trace.finish(env.now(), ScriptExecution.ERROR, e.message)
                env.error("Automation '${config.alias}' failed: ${e.message}")
            }
        }
        when (outcome) {
            RunController.Outcome.STARTED -> {
                inst.lastTriggered = now
                persistState(inst)
                publish(inst)
                // A run cancelled before its block ran (queued, restarted, turned off) is finished as cancelled.
                job?.invokeOnCompletion { cause -> if (cause is CancellationException) trace.finish(env.now(), ScriptExecution.CANCELLED) }
                env.bus.fire(EventTypes.AUTOMATION_TRIGGERED, buildJsonObject {
                    put("name", config.alias)
                    put("entity_id", inst.entityId)
                    put("source", triggerData["description"] as? String)
                    put("automation_id", inst.id)
                }, context)
            }
            RunController.Outcome.REJECTED_SINGLE -> {
                trace.finish(env.now(), ScriptExecution.FAILED_SINGLE)
                if (config.raw.str("max_exceeded") != "silent") env.warn("Automation '${config.alias}': already running")
            }
            RunController.Outcome.REJECTED_MAX -> {
                trace.finish(env.now(), ScriptExecution.FAILED_MAX_RUNS)
                if (config.raw.str("max_exceeded") != "silent") env.warn("Automation '${config.alias}': maximum number of runs exceeded")
            }
        }
    }

    private fun publish(inst: Instance) {
        val config = inst.config
        val state = when { config == null -> States.UNAVAILABLE; inst.enabled -> States.ON; else -> States.OFF }
        env.states.set(inst.entityId, state, buildJsonObject {
            put("id", inst.id)
            put("friendly_name", config?.alias ?: inst.raw.str("alias") ?: inst.id)
            put("last_triggered", inst.lastTriggered?.toString())
            put("mode", (config?.mode ?: RunMode.SINGLE).wire)
            put("current", inst.controller?.running ?: 0)
            if (config != null && (config.mode == RunMode.QUEUED || config.mode == RunMode.PARALLEL)) put("max", config.max)
            if (inst.source != SOURCE_USER) put("source", inst.source)
            inst.error?.let { put("error", it) }
        })
    }

    private fun persistState(inst: Instance) {
        val state = buildJsonObject {
            put("on", inst.enabled)
            put("last_triggered", inst.lastTriggered?.toString())
        }
        restored.update { it + (inst.id to state) }
    }

    private suspend fun forTargets(call: ServiceCall, f: suspend (Instance) -> Unit) {
        call.entityIds.mapNotNull(::byEntity).forEach { f(it) }
    }

    private fun registerServices() {
        val s = env.services
        s.register("automation", "turn_on") { call -> forTargets(call) { setEnabled(it.id, true) } }
        s.register("automation", "turn_off") { call ->
            val stop = (call.data["stop_actions"] as? JsonPrimitive)?.booleanOrNull ?: true
            forTargets(call) { setEnabled(it.id, false, stop) }
        }
        s.register("automation", "toggle") { call -> forTargets(call) { setEnabled(it.id, !it.enabled) } }
        s.register("automation", "trigger") { call ->
            val skip = (call.data["skip_condition"] as? JsonPrimitive)?.booleanOrNull ?: true
            @Suppress("UNCHECKED_CAST")
            val vars = (call.data["variables"] as? JsonObject)?.let { jsonToValue(it) as Map<String, Any?> } ?: emptyMap()
            forTargets(call) { trigger(it.id, vars, skip) }
        }
        s.register("automation", "reload") { reload() }
    }

    companion object {
        const val KEY = "core.automations"
        const val KEY_STATE = "core.automations.state"
        const val SOURCE_USER = "user"
        private val STATE_WRITE_DELAY = 2.seconds
    }
}
