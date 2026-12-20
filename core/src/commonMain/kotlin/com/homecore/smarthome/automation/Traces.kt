package com.homecore.smarthome.automation

import com.homecore.smarthome.entity.Context
import com.homecore.smarthome.platform.PlatformLock
import com.homecore.smarthome.template.valueToJson
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.datetime.Instant
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.concurrent.Volatile

/** One step of a run (HA trace step): an action, condition or the trigger. */
data class TraceStep(
    val path: String,
    val timestamp: Instant,
    val changedVariables: Map<String, Any?>? = null,
    val result: JsonObject? = null,
    val error: String? = null,
)

/** How a run ended (HA `script_execution`). */
object ScriptExecution {
    const val FINISHED = "finished"
    const val FAILED_CONDITIONS = "failed_conditions"
    const val FAILED_SINGLE = "failed_single"
    const val FAILED_MAX_RUNS = "failed_max_runs"
    const val CANCELLED = "cancelled"
    const val ABORTED = "aborted"
    const val ERROR = "error"
}

/**
 * The step-by-step record of one automation / script run. Parallel branches record concurrently: steps go into one
 * list under [lock] (no copy per step). A run keeps at most [MAX_STEPS]; later steps are dropped and [isTruncated]
 * says so.
 */
class RunTrace(
    val domain: String,
    val itemId: String,
    val runId: String,
    val context: Context,
    val config: JsonObject,
    val trigger: String?,
    val start: Instant,
    val blueprintInputs: JsonObject? = null,
) {
    private val lock = PlatformLock()
    private val stepList = ArrayList<TraceStep>()
    @Volatile private var truncated = false

    /** Every step recorded so far, in order (a copy). */
    val steps: List<TraceStep> get() = lock.locked { stepList.toList() }

    /** True when steps beyond [MAX_STEPS] were dropped. */
    val isTruncated: Boolean get() = truncated

    @Volatile var finish: Instant? = null; private set
    @Volatile var scriptExecution: String? = null; private set
    @Volatile var error: String? = null; private set
    val state: String get() = if (finish == null) "running" else "stopped"

    /** Adds a step; returns its index for [complete], or -1 when the step was dropped. */
    fun step(path: String, at: Instant, changedVariables: Map<String, Any?>? = null, result: JsonObject? = null, error: String? = null): Int =
        lock.locked {
            if (stepList.size >= MAX_STEPS) {
                truncated = true
                -1
            } else {
                stepList += TraceStep(path, at, changedVariables, result, error)
                stepList.size - 1
            }
        }

    /** Sets the result / error of step [index]. */
    fun complete(index: Int, result: JsonObject? = null, error: String? = null, changedVariables: Map<String, Any?>? = null) {
        if (index < 0) return
        lock.locked {
            if (index < stepList.size) {
                val s = stepList[index]
                stepList[index] = s.copy(result = result ?: s.result, error = error ?: s.error, changedVariables = changedVariables ?: s.changedVariables)
            }
        }
    }

    /** Ends the run once; later calls (a cancelled run, a run that already finished) change nothing. */
    fun finish(at: Instant, execution: String, error: String? = null) {
        lock.locked {
            if (finish != null) return@locked
            this.error = error
            scriptExecution = execution
            finish = at
        }
    }

    /** `trace/list` entry. */
    fun summary(): JsonObject = buildJsonObject {
        put("domain", domain)
        put("item_id", itemId)
        put("run_id", runId)
        put("state", state)
        put("script_execution", scriptExecution)
        put("timestamp", buildJsonObject { put("start", start.toString()); put("finish", finish?.toString()) })
        put("context", contextJson(context))
        put("trigger", trigger)
        put("last_step", steps.lastOrNull()?.path)
        error?.let { put("error", it) }
    }

    /** `trace/get`: the summary plus every step grouped by path, and the config that ran. */
    fun full(): JsonObject = buildJsonObject {
        summary().forEach { (k, v) -> put(k, v) }
        put("trace", JsonObject(steps.groupBy { it.path }.mapValues { (_, list) -> kotlinx.serialization.json.JsonArray(list.map(::stepJson)) }))
        put("truncated", truncated)
        put("config", config)
        put("blueprint_inputs", blueprintInputs ?: JsonNull)
    }

    private fun stepJson(s: TraceStep): JsonElement = buildJsonObject {
        put("path", s.path)
        put("timestamp", s.timestamp.toString())
        s.changedVariables?.let { put("changed_variables", valueToJson(it)) }
        s.result?.let { put("result", it) }
        s.error?.let { put("error", it) }
    }

    companion object {
        /** Steps kept per run. */
        const val MAX_STEPS = 1000

        fun contextJson(c: Context): JsonObject = buildJsonObject {
            put("id", c.id)
            put("parent_id", c.parentId)
            put("user_id", c.userId)
        }
    }
}

/** The last [perItem] runs of every automation and script. */
class TraceStore(private val perItem: Int = 5) {
    private val _traces = MutableStateFlow<Map<String, List<RunTrace>>>(emptyMap())
    val traces: StateFlow<Map<String, List<RunTrace>>> = _traces.asStateFlow()

    fun add(trace: RunTrace) {
        val key = "${trace.domain}.${trace.itemId}"
        _traces.update { m -> m + (key to ((m[key] ?: emptyList()) + trace).takeLast(perItem)) }
    }

    /** Newest last. [domain]/[itemId] null = all. */
    fun list(domain: String? = null, itemId: String? = null): List<RunTrace> =
        _traces.value.values.flatten().filter { (domain == null || it.domain == domain) && (itemId == null || it.itemId == itemId) }.sortedBy { it.start }

    fun get(domain: String, itemId: String, runId: String): RunTrace? = _traces.value["$domain.$itemId"]?.firstOrNull { it.runId == runId }

    fun clear(domain: String, itemId: String) = _traces.update { it - "$domain.$itemId" }
}

internal fun resultOf(vararg pairs: Pair<String, Any?>): JsonObject = JsonObject(pairs.associate { it.first to valueToJson(it.second) })
