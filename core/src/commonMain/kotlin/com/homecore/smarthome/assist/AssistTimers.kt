package com.homecore.smarthome.assist

import com.homecore.smarthome.entity.EntityRuntime
import com.homecore.smarthome.entity.newContextId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.datetime.Instant
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.time.Duration

/** A running Assist timer. */
data class AssistTimer(val id: String, val name: String?, val duration: Duration, val endsAt: Instant, val language: String)

/**
 * Timers started by voice ("set a timer for 5 minutes"). When one finishes the bus gets `assist_timer_finished`
 * (`timer_id`, `name`, `seconds`) for automations and the app to announce. In memory only (lost on restart, as in HA).
 */
class AssistTimers(private val runtime: EntityRuntime) {
    private val _timers = MutableStateFlow<Map<String, AssistTimer>>(emptyMap())
    val timers: StateFlow<Map<String, AssistTimer>> = _timers.asStateFlow()
    private val jobs = HashMap<String, Job>()
    var scope: CoroutineScope? = null

    fun start(duration: Duration, name: String?, language: String): AssistTimer {
        val sc = scope ?: throw IllegalStateException("Assist is not running")
        require(duration.isPositive() && duration <= MAX) { "A timer runs between 1 second and 24 hours" }
        require(_timers.value.size < MAX_TIMERS) { "Too many timers" }
        val t = AssistTimer(newContextId().take(10).lowercase(), name, duration, runtime.time.now() + duration, language)
        _timers.update { it + (t.id to t) }
        jobs[t.id] = sc.launch {
            delay(duration)
            _timers.update { it - t.id }
            jobs.remove(t.id)
            runtime.bus.fire(FINISHED, buildJsonObject { put("timer_id", t.id); put("name", t.name); put("seconds", duration.inWholeSeconds); put("language", language) })
        }
        return t
    }

    /** Cancels every timer (or the one named [name]); returns how many were cancelled. */
    fun cancel(name: String? = null): Int {
        val hit = _timers.value.values.filter { name == null || it.name.equals(name, ignoreCase = true) }
        hit.forEach { t -> jobs.remove(t.id)?.cancel(); _timers.update { it - t.id } }
        return hit.size
    }

    fun stop() { jobs.values.forEach { it.cancel() }; jobs.clear(); _timers.value = emptyMap() }

    companion object {
        const val FINISHED = "assist_timer_finished"
        val MAX: Duration = Duration.parse("24h")
        const val MAX_TIMERS = 20
    }
}
