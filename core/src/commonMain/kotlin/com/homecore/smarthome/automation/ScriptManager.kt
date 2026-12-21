package com.homecore.smarthome.automation

import com.homecore.smarthome.entity.Context
import com.homecore.smarthome.entity.ServiceCall
import com.homecore.smarthome.entity.States
import com.homecore.smarthome.entity.newContextId
import com.homecore.smarthome.template.TemplateException
import com.homecore.smarthome.template.TemplateState
import com.homecore.smarthome.template.jsonToValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.Instant
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * `script.*` entities (HA scripts): a sequence of actions with `fields` (inputs), a run mode and traces. Calling
 * `script.<id>` waits for the run to finish (and fails when it fails); `script.turn_on` starts it and returns.
 * The entity is `on` while a run is active.
 */
class ScriptManager(
    private val env: AutomationEnv,
    private val docs: JsonDocStore,
    private val traces: TraceStore,
    private val blueprints: BlueprintManager,
) {
    inner class Instance(val id: String, val entityId: String, val raw: JsonObject, val config: ScriptConfig?, val error: String?) {
        var controller: RunController? = null
        @kotlin.concurrent.Volatile var lastTriggered: Instant? = null
    }

    private val user = MutableStateFlow(docs.readList(KEY))
    private val _instances = MutableStateFlow<Map<String, Instance>>(emptyMap())
    val instances: StateFlow<Map<String, Instance>> = _instances.asStateFlow()
    private val lock = Mutex()
    private var scope: CoroutineScope? = null

    suspend fun start(parent: CoroutineScope) = lock.withLock {
        if (scope != null) return@withLock
        scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext.job))
        registerServices()
        syncLocked()
    }

    suspend fun stop() = lock.withLock {
        _instances.value.values.forEach { it.controller?.cancelAll() }
        scope?.coroutineContext?.job?.cancelAndJoin()
        _instances.value.values.forEach { env.states.remove(it.entityId) }
        scope = null
        _instances.value = emptyMap()
    }

    suspend fun reload() = lock.withLock {
        user.value = docs.readList(KEY)
        // Not cleared first: the previous instances carry lastTriggered and the removals are computed from them.
        syncLocked(force = true)
    }

    /** Stored configs, each with its `id`. */
    fun configs(): List<JsonObject> = user.value
    fun config(id: String): JsonObject? = user.value.firstOrNull { it.str("id") == id }?.let { JsonObject(it - "id") }

    suspend fun save(id: String, raw: JsonObject): ScriptConfig {
        if (id in RESERVED) throw ConfigException("'$id' is a reserved script name")
        val parsed = ConfigParser.script(id, blueprints.resolve(JsonObject(raw - "id")))
        lock.withLock {
            val item = JsonObject(mapOf("id" to JsonPrimitive(id)) + (raw - "id"))
            user.value = if (user.value.any { it.str("id") == id }) user.value.map { if (it.str("id") == id) item else it } else user.value + item
            docs.writeList(KEY, user.value)
            syncLocked()
        }
        return parsed
    }

    suspend fun delete(id: String) = lock.withLock {
        if (user.value.none { it.str("id") == id }) throw ConfigException("Script '$id' not found")
        user.value = user.value.filterNot { it.str("id") == id }
        docs.writeList(KEY, user.value)
        syncLocked()
    }

    fun byEntity(entityId: String): Instance? = _instances.value.values.firstOrNull { it.entityId == entityId }

    /**
     * Starts script [id] with [variables] (fields' defaults filled in). With [wait], suspends until the run ends and
     * throws [ActionFailed] when it failed or was rejected by its mode.
     */
    suspend fun run(id: String, variables: Map<String, Any?>, wait: Boolean, context: Context = Context()) {
        val inst = _instances.value[id] ?: throw ConfigException("Script '$id' not found")
        val config = inst.config ?: throw ActionFailed("Script '$id' is invalid: ${inst.error}")
        val controller = inst.controller ?: return
        val vars = LinkedHashMap<String, Any?>()
        for ((name, spec) in config.fields) {
            val default = (spec as? JsonObject)?.get("default")
            if (name !in variables && default != null) vars[name] = jsonToValue(default)
        }
        vars += variables
        env.state(inst.entityId)?.let { vars["this"] = TemplateState(it, env.timeZone) }
        val now = env.now()
        val trace = RunTrace("script", id, newContextId().take(16), context, inst.raw, "manual", now)
        traces.add(trace)
        trace.step("trigger", now, changedVariables = vars.filterKeys { it != "this" })
        env.bus.fire("script_started", kotlinx.serialization.json.buildJsonObject {
            put("name", config.alias)
            put("entity_id", inst.entityId)
        }, context)
        val done = CompletableDeferred<String?>()
        val (outcome, job) = controller.start {
            var failure: String? = null
            try {
                config.variables?.let { vars += env.renderVariables(it, vars) }
                ScriptExecutor(env, trace, context).run(config.sequence, VarScope(initial = vars), "sequence")
                trace.finish(env.now(), ScriptExecution.FINISHED)
            } catch (e: CancellationException) {
                trace.finish(env.now(), ScriptExecution.CANCELLED)
                done.complete("cancelled")
                throw e
            } catch (e: StopRun) {
                trace.finish(env.now(), if (e.error) ScriptExecution.ABORTED else ScriptExecution.FINISHED, if (e.error) e.reason else null)
                if (e.error) failure = e.reason
            } catch (e: TemplateException) {
                trace.finish(env.now(), ScriptExecution.ERROR, e.message); failure = e.message
            } catch (e: ActionFailed) {
                trace.finish(env.now(), ScriptExecution.ERROR, e.message); failure = e.message
            } catch (e: Exception) {
                trace.finish(env.now(), ScriptExecution.ERROR, e.message); failure = e.message ?: "failed"
            }
            failure?.let { env.error("Script '${config.alias}': $it") }
            done.complete(failure)
        }
        when (outcome) {
            RunController.Outcome.STARTED -> {
                inst.lastTriggered = now
                publish(inst)
                // A run cancelled before its block ran (queued, restarted, turned off) is still finished and unblocks `wait`.
                job?.invokeOnCompletion { cause ->
                    if (cause is CancellationException) {
                        trace.finish(env.now(), ScriptExecution.CANCELLED)
                        done.complete("cancelled")
                    } else if (cause != null) {
                        trace.finish(env.now(), ScriptExecution.ERROR, cause.message)
                        done.complete(cause.message ?: "failed")
                    }
                }
            }
            RunController.Outcome.REJECTED_SINGLE -> { trace.finish(env.now(), ScriptExecution.FAILED_SINGLE); if (wait) throw ActionFailed("Script '${config.alias}' is already running"); return }
            RunController.Outcome.REJECTED_MAX -> { trace.finish(env.now(), ScriptExecution.FAILED_MAX_RUNS); if (wait) throw ActionFailed("Script '${config.alias}' has too many runs"); return }
        }
        if (wait) done.await()?.let { throw ActionFailed(it) }
    }

    fun stopScript(id: String) = _instances.value[id]?.controller?.cancelAll()

    // ------------------------------------------------------------------ internals

    /** [force] re-creates every script (reload); otherwise unchanged ones keep their run state. */
    private fun syncLocked(force: Boolean = false) {
        val sc = scope ?: return
        val current = _instances.value
        val wanted = user.value.mapNotNull { c -> c.str("id")?.let { it to JsonObject(c - "id") } }.toMap()
        val next = LinkedHashMap<String, Instance>()
        for ((id, old) in current) if (id !in wanted) {
            old.controller?.cancelAll()
            env.services.unregister("script", id)
            env.states.remove(old.entityId)
        }
        for ((id, raw) in wanted) {
            val old = current[id]
            if (!force && old != null && old.raw == raw) { next[id] = old; continue }
            old?.controller?.cancelAll()
            val (config, error) = try { ConfigParser.script(id, blueprints.resolve(raw)) to null } catch (e: ConfigException) { null to e.message }
            val inst = Instance(id, "script.$id", raw, config, error)
            inst.lastTriggered = old?.lastTriggered
            if (config != null) {
                inst.controller = RunController(sc, config.mode, config.max) { publish(inst) }
                env.services.register("script", id) { call -> run(id, dataVars(call), wait = true, call.context) }
            } else env.error("Script '$id' is invalid: $error")
            next[id] = inst
            publish(inst)
        }
        _instances.value = next
    }

    private fun publish(inst: Instance) {
        val c = inst.config
        val running = inst.controller?.running ?: 0
        env.states.set(inst.entityId, if (c == null) States.UNAVAILABLE else if (running > 0) States.ON else States.OFF, buildJsonObject {
            put("friendly_name", c?.alias ?: inst.id)
            c?.icon?.let { put("icon", it) }
            put("last_triggered", inst.lastTriggered?.toString())
            put("mode", (c?.mode ?: RunMode.SINGLE).wire)
            put("current", running)
            if (c != null && (c.mode == RunMode.QUEUED || c.mode == RunMode.PARALLEL)) put("max", c.max)
            inst.error?.let { put("error", it) }
        })
    }

    @Suppress("UNCHECKED_CAST")
    private fun dataVars(call: ServiceCall): Map<String, Any?> = jsonToValue(call.data) as Map<String, Any?>

    private fun registerServices() {
        val s = env.services
        s.register("script", "turn_on") { call ->
            @Suppress("UNCHECKED_CAST")
            val vars = (call.data["variables"] as? JsonObject)?.let { jsonToValue(it) as Map<String, Any?> } ?: emptyMap()
            call.entityIds.mapNotNull(::byEntity).forEach { run(it.id, vars, wait = false, call.context) }
        }
        s.register("script", "turn_off") { call -> call.entityIds.mapNotNull(::byEntity).forEach { it.controller?.cancelAll() } }
        s.register("script", "toggle") { call ->
            call.entityIds.mapNotNull(::byEntity).forEach { if ((it.controller?.running ?: 0) > 0) it.controller?.cancelAll() else run(it.id, emptyMap(), wait = false, call.context) }
        }
        s.register("script", "reload") { reload() }
    }

    companion object {
        const val KEY = "core.scripts"
        val RESERVED = setOf("turn_on", "turn_off", "toggle", "reload")
    }
}
