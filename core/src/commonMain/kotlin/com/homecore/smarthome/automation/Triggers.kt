package com.homecore.smarthome.automation

import com.homecore.smarthome.entity.EntityState
import com.homecore.smarthome.entity.Event
import com.homecore.smarthome.entity.EventTypes
import com.homecore.smarthome.entity.StateMachine
import com.homecore.smarthome.template.RenderInfo
import com.homecore.smarthome.template.Template
import com.homecore.smarthome.template.TemplateDateTime
import com.homecore.smarthome.template.TemplateException
import com.homecore.smarthome.template.TemplateState
import com.homecore.smarthome.template.TimeDelta
import com.homecore.smarthome.template.jsonToValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.Instant
import kotlinx.datetime.atStartOfDayIn
import kotlinx.datetime.toInstant
import kotlinx.serialization.json.JsonArray
import com.homecore.smarthome.entity.ServiceTarget
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

/** Event names the hub fires for `homeassistant` (start/shutdown) triggers. */
object LifecycleEvents {
    const val STARTED = EventTypes.HOMECORE_STARTED
    const val STOP = "homecore_stop"
}

/** Called when a trigger fires, with the `trigger` variable. */
typealias TriggerAction = suspend (Map<String, Any?>) -> Unit

/**
 * Attaches triggers: each runs as a coroutine in the given scope and calls back with the `trigger` variable
 * (HA's trigger data: `platform`, `id`, `idx`, `entity_id`, `from_state`, `to_state`, `for`, `event`…).
 * `for:` timers use coroutine delays, so they follow virtual time in tests.
 */
class TriggerEngine(private val env: AutomationEnv) {

    /** Attaches every enabled trigger in [triggers]; cancel the returned job to detach all. */
    fun attachAll(scope: CoroutineScope, triggers: List<TriggerConfig>, variables: Map<String, Any?>, onTrigger: TriggerAction): Job {
        val parent = scope.launch(start = CoroutineStart.UNDISPATCHED) { awaitCancellation() }
        val child = CoroutineScope(scope.coroutineContext + Job(parent))
        triggers.forEachIndexed { i, t -> if (t.enabled) attach(child, t, i, variables, onTrigger) }
        return parent
    }

    private fun base(t: TriggerConfig, idx: Int): Map<String, Any?> = linkedMapOf(
        "platform" to t.platform, "id" to (t.id ?: idx.toString()), "idx" to idx.toString(), "alias" to t.alias,
    )

    fun attach(scope: CoroutineScope, t: TriggerConfig, idx: Int, variables: Map<String, Any?>, onTrigger: TriggerAction) {
        val base = base(t, idx)
        when (t) {
            is TriggerConfig.State -> stateTrigger(scope, t, base, variables, onTrigger)
            is TriggerConfig.NumericState -> numericTrigger(scope, t, base, variables, onTrigger)
            is TriggerConfig.Template -> templateTrigger(scope, t, base, variables, onTrigger)
            is TriggerConfig.Time -> t.at.forEach { at -> timeTrigger(scope, t, at, base, variables, onTrigger) }
            is TriggerConfig.TimePattern -> {
                val pattern = TimePattern.of(t)
                schedule(scope, { after -> pattern.next(after, env.timeZone) }) { at ->
                    onTrigger(base + mapOf("now" to TemplateDateTime(at, env.timeZone), "description" to "time pattern"))
                }
            }
            is TriggerConfig.Sun -> {
                val loc = env.location.value
                if (!loc.hasCoordinates) { env.error("Sun trigger needs the home's latitude and longitude"); return }
                val offset = env.renderDuration(t.offset, variables) ?: Duration.ZERO
                schedule(scope, { after -> SunCalc.next(after, loc.latitude!!, loc.longitude!!, env.timeZone, t.event == "sunrise", offset) }) { _ ->
                    onTrigger(base + mapOf("event" to t.event, "offset" to TimeDelta(offset), "description" to "sun event ${t.event}"))
                }
            }
            is TriggerConfig.Event -> scope.launch(start = CoroutineStart.UNDISPATCHED) {
                val types = t.eventTypes.map { env.renderString(it, variables) }.toSet()
                val wanted = t.eventData?.let { env.render(it, variables) as JsonObject }
                env.bus.events.collect { e ->
                    if ((e.type in types || "*" in types) && (wanted == null || subset(wanted, e.data))) {
                        onTrigger(base + mapOf("event" to eventValue(e), "description" to "event '${e.type}'"))
                    }
                }
            }
            is TriggerConfig.Lifecycle -> scope.launch(start = CoroutineStart.UNDISPATCHED) {
                val type = if (t.event == "start") LifecycleEvents.STARTED else LifecycleEvents.STOP
                env.bus.events.collect { e ->
                    if (e.type == type) onTrigger(base + mapOf("event" to t.event, "description" to "Home Assistant ${t.event}"))
                }
            }
            is TriggerConfig.Zone -> zoneTrigger(scope, t, base, variables, onTrigger)
            is TriggerConfig.Calendar -> t.entityIds.forEach { calendarTrigger(scope, t, it, base, variables, onTrigger) }
            is TriggerConfig.Webhook -> scope.launch(start = CoroutineStart.UNDISPATCHED) {
                val unregister = env.webhooks.register(t.webhookId, t.allowedMethods, t.localOnly) { req ->
                    onTrigger(base + mapOf(
                        "webhook_id" to t.webhookId, "json" to req.json?.let(::jsonToValue), "data" to req.data,
                        "query" to req.query, "method" to req.method.uppercase(), "description" to "webhook",
                    ))
                }
                try { awaitCancellation() } finally { unregister() }
            }
        }
    }

    // ------------------------------------------------------------------ zone

    /**
     * `zone` trigger: fires when a tracker goes from outside to inside the zone (`enter`) or the reverse (`leave`).
     * Both the old and the new state must tell their position (coordinates, or a state naming the zone); an
     * unavailable tracker never fires.
     */
    private fun zoneTrigger(scope: CoroutineScope, t: TriggerConfig.Zone, base: Map<String, Any?>, variables: Map<String, Any?>, onTrigger: TriggerAction) {
        val ids = t.entityIds.map { env.renderString(it, variables) }.toSet()
        val zoneId = env.renderString(t.zone, variables)
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            env.states.changes.collect { ch ->
                if (ch.entityId !in ids) return@collect
                val old = ch.oldState ?: return@collect
                val new = ch.newState ?: return@collect
                val zone = env.state(zoneId) ?: return@collect
                val was = com.homecore.smarthome.presence.Geo.contains(zone, old) ?: return@collect
                val now = com.homecore.smarthome.presence.Geo.contains(zone, new) ?: return@collect
                val fire = if (t.event == "enter") !was && now else was && !now
                if (!fire) return@collect
                onTrigger(base + mapOf(
                    "entity_id" to ch.entityId,
                    "from_state" to TemplateState(old, env.timeZone),
                    "to_state" to TemplateState(new, env.timeZone),
                    "zone" to TemplateState(zone, env.timeZone),
                    "event" to t.event,
                    "description" to "${ch.entityId} ${if (t.event == "enter") "entered" else "left"} $zoneId",
                ))
            }
        }
    }

    // ------------------------------------------------------------------ calendar

    /**
     * `calendar` trigger: asks the calendar entity for its events through `calendar.get_events` (so any calendar integration
     * works), computes the next start / end plus `offset`, sleeps until then (re-reading the calendar at least every
     * [CALENDAR_REFRESH]) and fires once per event. Events whose time already passed when the trigger attached do not fire.
     */
    private fun calendarTrigger(scope: CoroutineScope, t: TriggerConfig.Calendar, entityTemplate: String, base: Map<String, Any?>, variables: Map<String, Any?>, onTrigger: TriggerAction) {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val entityId = env.renderString(entityTemplate, variables)
            val offset = env.renderDuration(t.offset, variables) ?: Duration.ZERO
            val horizon = 24.hours
            var cursor = env.now()
            var warned = false
            while (true) {
                val now = env.now()
                val from = cursor - offset
                val to = maxOf(now, cursor) + horizon - offset
                val events = try {
                    val data = JsonObject(mapOf("start_date_time" to JsonPrimitive(from.toString()), "end_date_time" to JsonPrimitive(to.toString())))
                    val response = env.services.callWithResponse("calendar", "get_events", data, ServiceTarget.entities(entityId)).getOrThrow()
                    ((response?.get(entityId) as? JsonObject)?.get("events") as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (!warned) { warned = true; env.error("Calendar trigger on $entityId: ${e.message}") }
                    delay(CALENDAR_REFRESH); continue
                }
                warned = false
                val timed = events.mapNotNull { ev ->
                    val at = parseCalendarTime((ev[if (t.event == "start") "start" else "end"] as? JsonPrimitive)?.content) ?: return@mapNotNull null
                    (at + offset) to ev
                }.filter { it.first > cursor }.sortedBy { it.first }
                val next = timed.firstOrNull()?.first
                if (next == null) { delay(CALENDAR_REFRESH); continue }
                val wait = next - env.now()
                if (wait > Duration.ZERO) {
                    delay(minOf(wait, CALENDAR_REFRESH))
                    if (env.now() < next) continue
                }
                for ((at, ev) in timed.filter { it.first == next }) {
                    try {
                        onTrigger(base + mapOf(
                            "entity_id" to entityId, "event" to t.event, "offset" to TimeDelta(offset), "description" to "calendar ${t.event}",
                            "calendar_event" to mapOf(
                                "start" to (ev["start"] as? JsonPrimitive)?.content, "end" to (ev["end"] as? JsonPrimitive)?.content,
                                "summary" to (ev["summary"] as? JsonPrimitive)?.content, "description" to (ev["description"] as? JsonPrimitive)?.content,
                                "location" to (ev["location"] as? JsonPrimitive)?.content,
                            ),
                        ))
                    } catch (e: CancellationException) { throw e } catch (e: Exception) { env.error("Trigger failed: ${e.message}") }
                }
                cursor = next
            }
        }
    }

    /** `YYYY-MM-DD HH:MM:SS` or `YYYY-MM-DD` (as `calendar.get_events` answers, in the home time zone) → instant. */
    private fun parseCalendarTime(s: String?): Instant? {
        if (s == null) return null
        val t = s.trim().replace(' ', 'T')
        return runCatching { kotlinx.datetime.LocalDateTime.parse(t).toInstant(env.timeZone) }.getOrNull()
            ?: runCatching { kotlinx.datetime.LocalDate.parse(t).atStartOfDayIn(env.timeZone) }.getOrNull()
            ?: runCatching { Instant.parse(s) }.getOrNull()
    }

    // ------------------------------------------------------------------ state

    private fun stateTrigger(scope: CoroutineScope, t: TriggerConfig.State, base: Map<String, Any?>, variables: Map<String, Any?>, onTrigger: TriggerAction) {
        val ids = t.entityIds.map { env.renderString(it, variables) }.toSet()
        val anyChange = t.to.explicitNull || t.from.explicitNull
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val pending = ForTimers<String?>()
            env.states.changes.collect { ch ->
                if (ch.entityId !in ids) return@collect
                val old = ch.oldState
                val new = ch.newState
                val newValue = new?.let { valueOf(it, t.attribute) }
                // A pending `for` timer ends as soon as the value it waits on changes.
                pending.get(ch.entityId)?.let { (_, value) ->
                    if (new == null || newValue != value) pending.cancel(ch.entityId)
                }
                val oldValue = old?.let { valueOf(it, t.attribute) }
                val matches = when {
                    new == null -> false
                    t.attribute != null -> oldValue != newValue && t.from.matches(oldValue) && t.to.matches(newValue)
                    anyChange -> (old == null || t.from.matches(old.state)) && t.to.matches(new.state)
                    else -> old?.state != new.state && (t.from.isAbsent || (old != null && t.from.matches(old.state))) && t.to.matches(new.state)
                } && (old == null || oldValue !in t.notFrom) && newValue !in t.notTo
                if (!matches) return@collect
                val data = base + mapOf(
                    "entity_id" to ch.entityId,
                    "from_state" to old?.let { TemplateState(it, env.timeZone) },
                    "to_state" to TemplateState(new!!, env.timeZone),
                    "attribute" to t.attribute,
                    "description" to "state of ${ch.entityId}",
                )
                val forDur = try { env.renderDuration(t.forDuration, variables + ("trigger" to data)) } catch (e: TemplateException) {
                    env.error("State trigger 'for': ${e.message}"); return@collect
                }
                if (forDur == null || forDur <= Duration.ZERO) onTrigger(data + ("for" to forDur?.let(::TimeDelta)))
                else pending.replace(ch.entityId, launch {
                    delay(forDur)
                    pending.forget(ch.entityId, coroutineContext.job)
                    onTrigger(data + ("for" to TimeDelta(forDur)))
                }, newValue)
            }
        }
    }

    private fun valueOf(s: EntityState, attribute: String?): String? =
        if (attribute == null) s.state else s.attributes[attribute]?.let { ConditionChecker.attrString(it) }

    // ------------------------------------------------------------------ numeric_state

    private fun numericTrigger(scope: CoroutineScope, t: TriggerConfig.NumericState, base: Map<String, Any?>, variables: Map<String, Any?>, onTrigger: TriggerAction) {
        val ids = t.entityIds.map { env.renderString(it, variables) }.toSet()
        fun matches(s: EntityState?): Boolean {
            s ?: return false
            return try {
                val v = ConditionChecker.numericValue(env, s, t.attribute, t.valueTemplate, variables) ?: return false
                ConditionChecker.inRange(v, ConditionChecker.threshold(env, t.above, variables), ConditionChecker.threshold(env, t.below, variables), t.above != null, t.below != null)
            } catch (e: TemplateException) {
                env.error("numeric_state ${s.entityId}: ${e.message}"); false
            }
        }
        // Armed per entity: only a transition from "not matching" to "matching" fires (an entity already in range at
        // attach time does not).
        val armed = HashMap<String, Boolean>()
        ids.forEach { armed[it] = matches(env.state(it)) }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val pending = ForTimers<Unit>()
            env.states.changes.collect { ch ->
                if (ch.entityId !in ids) return@collect
                val m = matches(ch.newState)
                val was = armed[ch.entityId] ?: false
                armed[ch.entityId] = m
                if (!m) { pending.cancel(ch.entityId); return@collect }
                if (was) return@collect
                val data = base + mapOf(
                    "entity_id" to ch.entityId,
                    "from_state" to ch.oldState?.let { TemplateState(it, env.timeZone) },
                    "to_state" to TemplateState(ch.newState!!, env.timeZone),
                    "above" to t.above?.let { jsonToValue(it) }, "below" to t.below?.let { jsonToValue(it) },
                    "description" to "numeric state of ${ch.entityId}",
                )
                val forDur = try { env.renderDuration(t.forDuration, variables + ("trigger" to data)) } catch (e: TemplateException) { env.error(e.message ?: "for"); return@collect }
                if (forDur == null || forDur <= Duration.ZERO) onTrigger(data + ("for" to null))
                else pending.replace(ch.entityId, launch {
                    delay(forDur)
                    pending.forget(ch.entityId, coroutineContext.job)
                    onTrigger(data + ("for" to TimeDelta(forDur)))
                }, Unit)
            }
        }
    }

    // ------------------------------------------------------------------ template

    private fun templateTrigger(scope: CoroutineScope, t: TriggerConfig.Template, base: Map<String, Any?>, variables: Map<String, Any?>, onTrigger: TriggerAction) {
        val template = env.template(t.valueTemplate)
        fun render(): RenderInfo? = try {
            template.renderWithInfo(env, variables)
        } catch (e: TemplateException) {
            env.error("Template trigger: ${e.message}"); null
        }
        // `info`, `last` and `pending` are only touched under `lock`: the collector, the minute timer and the `for:`
        // timer (which clears itself when it fires) all run on different coroutines.
        val lock = Mutex()
        var info = render()
        var last = info?.let { Template.resultAsBoolean(it.value) } ?: false
        var pending: Job? = null
        suspend fun evaluate(changed: EntityState?, old: EntityState?) = lock.withLock {
            info = render()
            val now = info?.let { Template.resultAsBoolean(it.value) } ?: false
            val was = last
            last = now
            if (!now) { pending?.cancel(); pending = null; return@withLock }
            if (was) return@withLock
            val data = base + mapOf(
                "entity_id" to changed?.entityId, "from_state" to old?.let { TemplateState(it, env.timeZone) },
                "to_state" to changed?.let { TemplateState(it, env.timeZone) }, "description" to "template",
            )
            val forDur = try { env.renderDuration(t.forDuration, variables + ("trigger" to data)) } catch (e: TemplateException) { env.error(e.message ?: "for"); return@withLock }
            if (forDur == null || forDur <= Duration.ZERO) onTrigger(data + ("for" to null))
            else {
                pending?.cancel()
                pending = scope.launch {
                    delay(forDur)
                    lock.withLock { if (pending === coroutineContext.job) pending = null }
                    onTrigger(data + ("for" to TimeDelta(forDur)))
                }
            }
        }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            env.states.changes.collect { ch ->
                val relevant = lock.withLock { info.let { it == null || it.dependsOn(ch.entityId) } }
                if (relevant) evaluate(ch.newState, ch.oldState)
            }
        }
        // Templates using now() are re-rendered at the start of every minute.
        scope.launch {
            while (true) {
                val now = env.now()
                val next = Instant.fromEpochSeconds((now.epochSeconds / 60 + 1) * 60)
                delay(next - now)
                if (lock.withLock { info?.usesNow != false }) evaluate(null, null)
            }
        }
    }

    // ------------------------------------------------------------------ time

    private fun timeTrigger(scope: CoroutineScope, t: TriggerConfig.Time, at: JsonElement, base: Map<String, Any?>, variables: Map<String, Any?>, onTrigger: TriggerAction) {
        val weekdays = t.weekdays?.map(TimeSpec::weekdayIndex)?.toSet()
        val (spec, offset) = when (at) {
            is JsonObject -> (at.str("entity_id") ?: "") to (env.renderDuration(at["offset"], variables) ?: Duration.ZERO)
            else -> env.render(at, variables).let { (it as? JsonPrimitive)?.content.orEmpty() } to Duration.ZERO
        }
        fun fire(): suspend (Instant) -> Unit = { instant ->
            onTrigger(base + mapOf("now" to TemplateDateTime(instant, env.timeZone), "description" to "time", "entity_id" to spec.takeIf { StateMachine.isValidEntityId(it) }))
        }
        TimeSpec.parseTime(spec)?.let { time ->
            schedule(scope, { after -> nextLocalTime(after, time, env.timeZone, weekdays) }, fire())
            return
        }
        if (!StateMachine.isValidEntityId(spec)) { env.error("Invalid time '$spec'"); return }
        // Entity-based: input_datetime (time-only = daily, with date = once) or a timestamp sensor. Rescheduled when it changes.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            env.states.states.map { it[spec] }.distinctUntilChanged().collectLatest { s ->
                s ?: return@collectLatest
                val a = s.attributes
                val hasDate = (a["has_date"] as? JsonPrimitive)?.content == "true"
                val hasTime = (a["has_time"] as? JsonPrimitive)?.content == "true"
                val next: (Instant) -> Instant? = when {
                    s.domain == "input_datetime" && hasTime && !hasDate -> {
                        val time = TimeSpec.parseTime(s.state) ?: return@collectLatest
                        { after -> nextLocalTime(after - offset, time, env.timeZone, weekdays) + offset }
                    }
                    else -> {
                        val instant = (a["timestamp"] as? JsonPrimitive)?.content?.toDoubleOrNull()?.takeIf { s.domain == "input_datetime" }
                            ?.let { Instant.fromEpochMilliseconds((it * 1000).toLong()) }
                            ?: com.homecore.smarthome.template.Builtins.parseDateTime(s.state, env.timeZone)
                            ?: return@collectLatest
                        val target = instant + offset
                        { after -> target.takeIf { it > after } }
                    }
                }
                runSchedule(next, fire())
            }
        }
    }

    /** Runs [next] → fire loops in [scope]. */
    private fun schedule(scope: CoroutineScope, next: (Instant) -> Instant?, fire: suspend (Instant) -> Unit) {
        scope.launch { runSchedule(next, fire) }
    }

    /**
     * Sleeps until each next instant and fires. Sleeps at most a minute at a time and re-reads the clock, so a
     * wall-clock that drifts or jumps (NTP, suspend) is followed.
     */
    private suspend fun runSchedule(next: (Instant) -> Instant?, fire: suspend (Instant) -> Unit) {
        var target = next(env.now()) ?: return
        while (true) {
            val wait = target - env.now()
            if (wait > Duration.ZERO) { delay(minOf(wait, 1.minutes)); continue }
            try { fire(target) } catch (e: CancellationException) { throw e } catch (e: Exception) { env.error("Trigger failed: ${e.message}") }
            target = next(maxOf(target, env.now())) ?: return
        }
    }

    // ------------------------------------------------------------------ helpers

    private fun eventValue(e: Event): Map<String, Any?> = mapOf(
        "event_type" to e.type, "data" to jsonToValue(e.data), "origin" to "LOCAL",
        "time_fired" to TemplateDateTime(e.timeFired, env.timeZone),
        "context" to mapOf("id" to e.context.id, "parent_id" to e.context.parentId, "user_id" to e.context.userId),
    )

    companion object {
        private val CALENDAR_REFRESH: Duration = 5.minutes

        /** HA event_data matching: every key of [wanted] equals the event's (recursively for mappings). */
        fun subset(wanted: JsonObject, data: JsonObject): Boolean = wanted.all { (k, v) ->
            val actual = data[k] ?: return@all false
            when {
                v is JsonObject && actual is JsonObject -> subset(v, actual)
                v is JsonPrimitive && actual is JsonPrimitive -> v.content == actual.content
                else -> v == actual
            }
        }
    }
}

/** `time_pattern` hours/minutes/seconds: `*`, `/n` or a number; larger units unset → `*`, smaller unset → 0. */
internal class TimePattern(private val hours: (Int) -> Boolean, private val minutes: (Int) -> Boolean, private val seconds: (Int) -> Boolean) {
    fun next(after: Instant, zone: kotlinx.datetime.TimeZone): Instant {
        var t = Instant.fromEpochSeconds(after.epochSeconds + 1)
        repeat(200_000) {
            val l = t.toLocalDateTime(zone)
            when {
                !hours(l.hour) -> t = Instant.fromEpochSeconds(t.epochSeconds + (59 - l.minute) * 60 + (60 - l.second))
                !minutes(l.minute) -> t = Instant.fromEpochSeconds(t.epochSeconds + (60 - l.second))
                !seconds(l.second) -> t = Instant.fromEpochSeconds(t.epochSeconds + 1)
                else -> return t
            }
        }
        return t
    }

    companion object {
        fun of(t: TriggerConfig.TimePattern): TimePattern {
            var h = t.hours
            var m = t.minutes
            var s = t.seconds
            if (m == null && h != null) m = "0"
            if (s == null && (m != null || h != null)) s = "0"
            return TimePattern(matcher(h), matcher(m), matcher(s))
        }

        private fun matcher(v: String?): (Int) -> Boolean = when {
            v == null || v == "*" -> { _ -> true }
            v.startsWith("/") -> { n -> val d = v.drop(1).toInt(); n % d == 0 }
            else -> { n -> n == v.toInt() }
        }
    }
}

/**
 * The `for:` timers of one trigger, by key (an entity). Every access takes [lock], so the collector and the timers
 * (which remove themselves when they fire) can use it from different coroutines. Starting a timer cancels the one
 * it replaces: a key never has two timers pending.
 */
private class ForTimers<V> {
    private val lock = Mutex()
    private val entries = HashMap<String, Pair<Job, V>>()

    suspend fun get(key: String): Pair<Job, V>? = lock.withLock { entries[key] }

    suspend fun replace(key: String, job: Job, value: V) = lock.withLock {
        entries.put(key, job to value)?.first?.cancel()
    }

    suspend fun cancel(key: String) = lock.withLock { entries.remove(key)?.first?.cancel() }

    /** Forgets the timer of [key] when it is [job] (a timer that fired, or was replaced meanwhile, leaves no entry). */
    suspend fun forget(key: String, job: Job) = lock.withLock {
        if (entries[key]?.first === job) entries.remove(key)
    }
}
