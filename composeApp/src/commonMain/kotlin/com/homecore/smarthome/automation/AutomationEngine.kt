package com.homecore.smarthome.automation

import com.homecore.smarthome.debug.DebugLogger
import com.homecore.smarthome.debug.LogChannel
import com.homecore.smarthome.debug.LogDirection
import com.homecore.smarthome.model.AutomationAction
import com.homecore.smarthome.model.AutomationCondition
import com.homecore.smarthome.model.AutomationRule
import com.homecore.smarthome.model.AutomationTrigger
import com.homecore.smarthome.model.DeviceCommand
import com.homecore.smarthome.model.SmartDevice
import com.homecore.smarthome.model.metric
import com.homecore.smarthome.platform.currentTimeMillis
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.datetime.Clock
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime

/**
 * Local automation runtime with Home Assistant semantics:
 *  - `state` triggers fire on the transition to the target state,
 *  - `numeric_state` triggers fire when the value *enters* the above/below window,
 *  - `time` triggers fire once per matching minute,
 *  - conditions are AND-ed, actions run sequentially, mode = single (no re-entry while running).
 * Used by the Mock backend; HomeCore Hub and Home Assistant run automations server-side.
 */
class AutomationEngine(
    private val scope: CoroutineScope,
    private val logger: DebugLogger,
    private val devices: StateFlow<List<SmartDevice>>,
    private val rules: () -> List<AutomationRule>,
    private val send: suspend (DeviceCommand) -> Result<*>,
    private val runScene: suspend (String) -> Result<*>,
    private val onTriggered: (ruleId: String, millis: Long) -> Unit,
    private val notify: (String) -> Unit,
    private val clock: () -> Pair<Int, Int> = ::localHourMinute,
) {
    private var jobs = mutableListOf<Job>()
    private val running = mutableSetOf<String>()
    private var lastMinuteFired = mutableMapOf<String, String>()

    fun start() {
        stop()
        jobs += scope.launch {
            var previous: Map<String, SmartDevice>? = null
            devices.collect { list ->
                val now = list.associateBy { it.id }
                previous?.let { prev -> evaluateStateTriggers(prev, now) }
                previous = now
            }
        }
        jobs += scope.launch {
            while (isActive) {
                evaluateTimeTriggers()
                delay(15_000)
            }
        }
    }

    fun stop() { jobs.forEach { it.cancel() }; jobs.clear() }

    /** Manual "Run actions" (skips triggers + conditions, like HA's automation.trigger). */
    fun runNow(ruleId: String) {
        rules().firstOrNull { it.id == ruleId }?.let { fire(it, "manual", checkConditions = false) }
    }

    internal fun evaluateStateTriggers(prev: Map<String, SmartDevice>, now: Map<String, SmartDevice>) {
        for (rule in rules().filter { it.enabled }) {
            val hit = rule.triggers.firstOrNull { t ->
                when (t) {
                    is AutomationTrigger.State -> {
                        val a = prev[t.deviceId]; val b = now[t.deviceId]
                        a != null && b != null && a.isOn != b.isOn && b.isOn == t.on
                    }
                    is AutomationTrigger.NumericState -> {
                        val a = prev[t.deviceId]?.metric(t.metric); val b = now[t.deviceId]?.metric(t.metric)
                        a != null && b != null && !inWindow(a, t.above, t.below) && inWindow(b, t.above, t.below)
                    }
                    is AutomationTrigger.Time -> false
                }
            }
            if (hit != null) fire(rule, describe(hit))
        }
    }

    private fun evaluateTimeTriggers() {
        val (h, m) = clock()
        val stamp = "${h.toString().padStart(2, '0')}:${m.toString().padStart(2, '0')}"
        for (rule in rules().filter { it.enabled }) {
            val t = rule.triggers.filterIsInstance<AutomationTrigger.Time>().firstOrNull { it.at == stamp } ?: continue
            if (lastMinuteFired[rule.id] == stamp) continue
            lastMinuteFired[rule.id] = stamp
            fire(rule, describe(t))
        }
    }

    fun conditionsPass(rule: AutomationRule): Boolean {
        val map = devices.value.associateBy { it.id }
        return rule.conditions.all { c ->
            when (c) {
                is AutomationCondition.State -> map[c.deviceId]?.isOn == c.on
                is AutomationCondition.NumericState -> map[c.deviceId]?.metric(c.metric)?.let { inWindow(it, c.above, c.below) } == true
                is AutomationCondition.TimeWindow -> {
                    val (h, m) = clock(); val now = h * 60 + m
                    val a = minutes(c.after); val b = minutes(c.before)
                    if (a == null || b == null) true else if (a <= b) now in a..b else now >= a || now <= b
                }
            }
        }
    }

    private fun fire(rule: AutomationRule, reason: String, checkConditions: Boolean = true) {
        if (rule.id in running) return
        if (checkConditions && !conditionsPass(rule)) {
            logger.log(LogChannel.SYSTEM, LogDirection.INFO, "Automation '${rule.name}' triggered by $reason — conditions not met")
            return
        }
        running += rule.id
        onTriggered(rule.id, currentTimeMillis())
        logger.log(LogChannel.SYSTEM, LogDirection.INFO, "Automation '${rule.name}' triggered by $reason")
        scope.launch {
            try {
                for (action in rule.actions) {
                    when (action) {
                        is AutomationAction.Device -> send(action.command).onFailure {
                            logger.log(LogChannel.SYSTEM, LogDirection.ERROR, "'${rule.name}': ${it.message}")
                        }
                        is AutomationAction.Scene -> runScene(action.sceneId)
                        is AutomationAction.Delay -> delay(action.seconds * 1000L)
                        is AutomationAction.Notify -> notify(action.message)
                    }
                }
            } finally {
                running -= rule.id
            }
        }
    }

    companion object {
        fun inWindow(v: Double, above: Double?, below: Double?) = (above == null || v > above) && (below == null || v < below)

        fun minutes(hhmm: String): Int? {
            val p = hhmm.split(':'); if (p.size != 2) return null
            val h = p[0].toIntOrNull() ?: return null; val m = p[1].toIntOrNull() ?: return null
            return h * 60 + m
        }

        fun describe(t: AutomationTrigger) = when (t) {
            is AutomationTrigger.Time -> "time ${t.at}"
            is AutomationTrigger.State -> "${t.deviceId} → ${if (t.on) "on" else "off"}"
            is AutomationTrigger.NumericState -> "${t.deviceId}.${t.metric.name.lowercase()}" +
                (t.above?.let { " > $it" } ?: "") + (t.below?.let { " < $it" } ?: "")
        }
    }
}

fun localHourMinute(): Pair<Int, Int> {
    val t = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault())
    return t.hour to t.minute
}

