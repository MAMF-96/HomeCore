package com.homecore.smarthome.automation

import com.homecore.smarthome.entity.Context
import com.homecore.smarthome.entity.ServiceTarget
import com.homecore.smarthome.template.TemplateException
import com.homecore.smarthome.template.jsonToValue
import com.homecore.smarthome.template.toLongOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/** `stop:` ended the run (not an error unless [error]). */
class StopRun(val reason: String, val error: Boolean, val response: Any? = null) : Exception(reason)

/** An action failed and `continue_on_error` was not set. */
class ActionFailed(message: String) : Exception(message)

/** Run variables with HA scoping: nested sequences see outer variables; assigning updates the scope that defines it. */
class VarScope(private val parent: VarScope? = null, initial: Map<String, Any?> = emptyMap()) {
    private val local = LinkedHashMap(initial)

    fun all(): Map<String, Any?> = (parent?.all() ?: emptyMap()) + local
    fun child(extra: Map<String, Any?> = emptyMap()) = VarScope(this, extra)
    fun define(name: String, value: Any?) { local[name] = value }

    /** Updates the nearest scope defining [name], else defines it here. */
    fun assign(name: String, value: Any?) {
        var s: VarScope? = this
        while (s != null) { if (name in s.local) { s.local[name] = value; return }; s = s.parent }
        local[name] = value
    }
}

/**
 * Runs an action sequence (HA script semantics) and records every step in [trace]. Throws [StopRun] for `stop`,
 * [ActionFailed] for an error, and stops silently (returns false) when a `condition` action fails.
 */
class ScriptExecutor(
    private val env: AutomationEnv,
    private val trace: RunTrace,
    private val context: Context,
) {
    private val conditions = ConditionChecker(env)

    /** The context of a call this run makes: the run's own user, admin flag and transport are kept (a script runs as its caller). */
    private fun childContext(): Context = Context(parentId = context.id, userId = context.userId, isAdmin = context.isAdmin, source = context.source)
    private val triggers = TriggerEngine(env)

    /** Returns false when a `condition` action halted the sequence. */
    suspend fun run(actions: List<ActionConfig>, scope: VarScope, prefix: String): Boolean {
        for ((i, a) in actions.withIndex()) {
            if (!a.enabled) continue
            yield()
            if (!runOne(a, scope, "$prefix/$i")) return false
        }
        return true
    }

    private suspend fun runOne(a: ActionConfig, scope: VarScope, path: String): Boolean {
        val step = trace.step(path, env.now())
        try {
            return execute(a, scope, path, step)
        } catch (e: CancellationException) {
            throw e
        } catch (e: StopRun) {
            trace.complete(step, resultOf("stop" to e.reason, "error" to e.error))
            throw e
        } catch (e: ActionFailed) {
            if (a.continueOnError) { trace.complete(step, error = e.message); return true }
            trace.complete(step, error = e.message)
            throw e
        } catch (e: TemplateException) {
            trace.complete(step, error = e.message)
            if (a.continueOnError) return true
            throw ActionFailed("${a.alias ?: path}: ${e.message}")
        } catch (e: ConfigException) {
            trace.complete(step, error = e.message)
            throw ActionFailed("${a.alias ?: path}: ${e.message}")
        }
    }

    private suspend fun execute(a: ActionConfig, scope: VarScope, path: String, step: Int): Boolean {
        val vars = scope.all()
        when (a) {
            is ActionConfig.Service -> {
                val service = env.renderString(a.service, vars)
                val (domain, name) = service.split('.', limit = 2).takeIf { it.size == 2 } ?: throw ActionFailed("Invalid service '$service'")
                val data = env.render(a.data, vars) as JsonObject
                val target = when (val t = a.target?.let { env.render(it, vars) }) {
                    null -> ServiceTarget()
                    is JsonObject -> ServiceTarget.fromData(t)
                    is JsonPrimitive -> ServiceTarget.fromData(JsonObject(mapOf("entity_id" to t)))
                    else -> throw ActionFailed("Invalid target")
                }
                trace.complete(step, buildJsonObject {
                    put("params", buildJsonObject {
                        put("domain", domain); put("service", name); put("service_data", com.homecore.smarthome.entity.ServiceRegistry.withoutSecrets(data))
                        put("target", buildJsonObject {
                            if (target.entityIds.isNotEmpty()) put("entity_id", JsonArray(target.entityIds.map(::JsonPrimitive)))
                            if (target.deviceIds.isNotEmpty()) put("device_id", JsonArray(target.deviceIds.map(::JsonPrimitive)))
                            if (target.areaIds.isNotEmpty()) put("area_id", JsonArray(target.areaIds.map(::JsonPrimitive)))
                        })
                    })
                    put("running_script", false)
                })
                val response = env.services.callWithResponse(domain, name, data, target, childContext()).getOrElse { e ->
                    if (e is CancellationException) throw e
                    throw ActionFailed("$domain.$name: ${e.message}")
                }
                a.responseVariable?.let { scope.assign(it, response?.let(::jsonToValue) ?: emptyMap<String, Any?>()) }
            }
            is ActionConfig.Scene -> {
                val entity = env.renderString(a.sceneEntityId, vars)
                trace.complete(step, resultOf("params" to mapOf("domain" to "scene", "service" to "turn_on", "target" to mapOf("entity_id" to listOf(entity)))))
                env.services.call("scene", "turn_on", JsonObject(emptyMap()), ServiceTarget.entities(entity), childContext())
                    .onFailure { e -> if (e is CancellationException) throw e; throw ActionFailed("scene.turn_on: ${e.message}") }
            }
            is ActionConfig.Delay -> {
                val d = env.renderDuration(a.duration, vars) ?: Duration.ZERO
                trace.complete(step, resultOf("delay" to d.inWholeMilliseconds / 1000.0, "done" to false))
                delay(d)
                trace.complete(step, resultOf("delay" to d.inWholeMilliseconds / 1000.0, "done" to true))
            }
            is ActionConfig.WaitTemplate -> {
                val timeout = env.renderDuration(a.timeout, vars)
                val started = env.now()
                val template = env.template(a.template)
                fun check() = runCatching { com.homecore.smarthome.template.Template.resultAsBoolean(template.renderNative(env, scope.all())) }.getOrDefault(false)
                val completed = if (check()) true else (withTimeoutOrNull(timeout ?: Duration.INFINITE) {
                    while (!check()) {
                        // Re-check on any state change, and at least every minute (for templates using now()).
                        withTimeoutOrNull(1.minutes) { env.states.states.drop(1).first() }
                    }
                    true
                } ?: false)
                val wait = mapOf("completed" to completed, "remaining" to timeout?.let { (it - (env.now() - started)).coerceAtLeast(Duration.ZERO).inWholeMilliseconds / 1000.0 })
                scope.assign("wait", wait)
                trace.complete(step, resultOf("wait" to wait), changedVariables = mapOf("wait" to wait))
                if (!completed && !a.continueOnTimeout) throw StopRun("wait_template timed out", error = true)
            }
            is ActionConfig.WaitForTrigger -> {
                val timeout = env.renderDuration(a.timeout, vars)
                val started = env.now()
                val hit = CompletableDeferred<Map<String, Any?>>()
                val fired = coroutineScope {
                    val job = triggers.attachAll(this, a.triggers, vars) { data -> hit.complete(data) }
                    try { withTimeoutOrNull(timeout ?: Duration.INFINITE) { hit.await() } } finally { job.cancel() }
                }
                val wait = mapOf(
                    "trigger" to fired,
                    "remaining" to timeout?.let { (it - (env.now() - started)).coerceAtLeast(Duration.ZERO).inWholeMilliseconds / 1000.0 },
                )
                scope.assign("wait", wait)
                trace.complete(step, resultOf("wait" to mapOf("trigger" to fired?.let { mapOf("description" to it["description"]) }, "remaining" to wait["remaining"])), changedVariables = mapOf("wait" to wait))
                if (fired == null && !a.continueOnTimeout) throw StopRun("wait_for_trigger timed out", error = true)
            }
            is ActionConfig.Choose -> {
                var chosen = -1
                for ((i, opt) in a.options.withIndex()) {
                    if (conditions.all(opt.first, vars, trace, "$path/choose/$i/conditions")) { chosen = i; break }
                }
                if (chosen >= 0) {
                    trace.complete(step, resultOf("choice" to chosen.toLong()))
                    return run(a.options[chosen].second, scope.child(), "$path/choose/$chosen/sequence")
                }
                trace.complete(step, resultOf("choice" to "default"))
                a.default?.let { return run(it, scope.child(), "$path/default") }
            }
            is ActionConfig.If -> {
                val ok = conditions.all(a.conditions, vars, trace, "$path/if/condition")
                trace.complete(step, resultOf("choice" to if (ok) "then" else "else"))
                if (ok) return run(a.then, scope.child(), "$path/then")
                a.otherwise?.let { return run(it, scope.child(), "$path/else") }
            }
            is ActionConfig.Repeat -> return repeat(a, scope, path, step)
            is ActionConfig.Parallel -> {
                coroutineScope {
                    a.branches.mapIndexed { i, branch -> async { run(branch, scope.child(), "$path/parallel/$i/sequence") } }.awaitAll()
                }
            }
            is ActionConfig.Sequence -> return run(a.actions, scope.child(), "$path/sequence")
            is ActionConfig.Variables -> {
                val added = env.renderVariables(a.variables, vars)
                added.forEach { (k, v) -> scope.assign(k, v) }
                trace.complete(step, changedVariables = added)
            }
            is ActionConfig.Stop -> {
                val response = a.responseVariable?.let { vars[it] }
                throw StopRun(env.renderString(a.reason, vars), a.error, response)
            }
            is ActionConfig.FireEvent -> {
                val type = env.renderString(a.event, vars)
                val data = env.render(a.eventData, vars) as JsonObject
                env.bus.fire(type, data, childContext())
                trace.complete(step, resultOf("event" to type, "event_data" to jsonToValue(data)))
            }
            is ActionConfig.Condition -> {
                val ok = conditions.check(a.condition, vars, null)
                trace.complete(step, resultOf("result" to ok))
                if (!ok) return false
            }
        }
        return true
    }

    private suspend fun repeat(a: ActionConfig.Repeat, scope: VarScope, path: String, step: Int): Boolean {
        val vars = scope.all()
        suspend fun iteration(index: Int, last: Boolean?, item: Any?): Boolean {
            val repeatVar = linkedMapOf<String, Any?>("first" to (index == 1), "index" to index.toLong())
            if (last != null) repeatVar["last"] = last
            if (a.forEach != null) repeatVar["item"] = item
            val s = scope.child(mapOf("repeat" to repeatVar))
            trace.step("$path/repeat", env.now(), changedVariables = mapOf("repeat" to repeatVar))
            return run(a.sequence, s, "$path/repeat/sequence")
        }
        when {
            a.count != null -> {
                val n = toLongOrNull(jsonToValue(env.render(a.count, vars))) ?: throw ActionFailed("repeat count is not a number")
                if (n > MAX_ITERATIONS) throw ActionFailed("repeat count above $MAX_ITERATIONS")
                for (i in 1..n.toInt()) if (!iteration(i, i == n.toInt(), null)) return false
            }
            a.forEach != null -> {
                val items = when (val v = jsonToValue(env.render(a.forEach, vars))) {
                    is List<*> -> v
                    is String -> v.split(',').map { it.trim() }
                    is Map<*, *> -> v.entries.map { mapOf("key" to it.key, "value" to it.value) }
                    null -> emptyList()
                    else -> listOf(v)
                }
                if (items.size > MAX_ITERATIONS) throw ActionFailed("for_each above $MAX_ITERATIONS items")
                items.forEachIndexed { i, item -> if (!iteration(i + 1, i == items.lastIndex, item)) return false }
            }
            a.whileConditions != null -> {
                var i = 1
                while (true) {
                    val rv = mapOf("repeat" to mapOf("first" to (i == 1), "index" to i.toLong()))
                    if (!conditions.all(a.whileConditions, scope.all() + rv, trace, "$path/repeat/while")) break
                    if (i > MAX_ITERATIONS) throw ActionFailed("repeat while stopped after $MAX_ITERATIONS iterations")
                    if (!iteration(i, null, null)) return false
                    i++
                }
            }
            a.untilConditions != null -> {
                var i = 1
                while (true) {
                    if (i > MAX_ITERATIONS) throw ActionFailed("repeat until stopped after $MAX_ITERATIONS iterations")
                    if (!iteration(i, null, null)) return false
                    val rv = mapOf("repeat" to mapOf("first" to (i == 1), "index" to i.toLong()))
                    if (conditions.all(a.untilConditions, scope.all() + rv, trace, "$path/repeat/until")) break
                    i++
                }
            }
        }
        trace.complete(step, resultOf("done" to true))
        return true
    }

    companion object {
        const val MAX_ITERATIONS = 10_000
    }
}
