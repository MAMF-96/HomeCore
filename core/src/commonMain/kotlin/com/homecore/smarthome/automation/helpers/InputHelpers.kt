package com.homecore.smarthome.automation.helpers

import com.homecore.smarthome.automation.AutomationEnv
import com.homecore.smarthome.automation.ConfigException
import com.homecore.smarthome.automation.TimeSpec
import com.homecore.smarthome.entity.States
import com.homecore.smarthome.template.TimeDelta
import com.homecore.smarthome.template.pyFloat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.Instant
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.atTime
import kotlinx.datetime.plus
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlin.math.round
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

private fun restoredState(r: JsonObject?): String? = r?.string("state")
private fun stateDoc(state: String) = buildJsonObject { put("state", state) }

// ---------------------------------------------------------------------------------------------- input_boolean

class InputBoolean(env: AutomationEnv, id: String, config: JsonObject) : Helper(env, id, config) {
    override val entityDomain = "input_boolean"
    private var on = false

    override fun start(scope: CoroutineScope, restored: JsonObject?) {
        on = config.flag("initial") ?: (restoredState(restored) == States.ON)
        show()
    }

    private fun show() = publish(if (on) States.ON else States.OFF) { put("editable", true) }

    override suspend fun service(service: String, data: JsonObject) {
        on = when (service) { "turn_on" -> true; "turn_off" -> false; "toggle" -> !on; else -> super.service(service, data).let { on } }
        show(); onChanged()
    }

    override fun restoreData() = stateDoc(if (on) States.ON else States.OFF)

    companion object {
        val TYPE = HelperType("input_boolean", { "input_boolean" }, mapOf("input_boolean" to setOf("turn_on", "turn_off", "toggle")),
            { o -> requireName(o); o }, ::InputBoolean)
    }
}

// ---------------------------------------------------------------------------------------------- input_number

class InputNumber(env: AutomationEnv, id: String, config: JsonObject) : Helper(env, id, config) {
    override val entityDomain = "input_number"
    private val min = config.number("min")!!
    private val max = config.number("max")!!
    private val step = config.number("step") ?: 1.0
    private var value = min

    override fun start(scope: CoroutineScope, restored: JsonObject?) {
        value = config.number("initial") ?: restoredState(restored)?.toDoubleOrNull()?.takeIf { it in min..max } ?: min
        show()
    }

    private fun show() = publish(pyFloat(value)) {
        put("initial", config.number("initial"))
        put("editable", true)
        put("min", min); put("max", max); put("step", step)
        put("mode", config.string("mode") ?: "slider")
        config.string("unit_of_measurement")?.let { put("unit_of_measurement", it) }
    }

    override suspend fun service(service: String, data: JsonObject) {
        val next = when (service) {
            "set_value" -> dataNumber(data, "value")
            "increment" -> value + step
            "decrement" -> value - step
            else -> return super.service(service, data)
        }
        if (next < min - 1e-9 || next > max + 1e-9) {
            if (service == "set_value") throw ConfigException("Invalid value $next for $entityId (range $min - $max)")
            return
        }
        value = round(next * 1e9) / 1e9
        show(); onChanged()
    }

    override fun restoreData() = stateDoc(pyFloat(value))

    companion object {
        val TYPE = HelperType("input_number", { "input_number" }, mapOf("input_number" to setOf("set_value", "increment", "decrement")), { o ->
            requireName(o)
            val min = o.number("min") ?: throw ConfigException("min is required")
            val max = o.number("max") ?: throw ConfigException("max is required")
            if (min >= max) throw ConfigException("max must be greater than min")
            val step = o.number("step") ?: 1.0
            if (step <= 0) throw ConfigException("step must be positive")
            o.number("initial")?.let { if (it < min || it > max) throw ConfigException("initial must be between min and max") }
            if (o.string("mode") != null && o.string("mode") !in setOf("box", "slider")) throw ConfigException("mode must be box or slider")
            o.with("step" to JsonPrimitive(step), "mode" to JsonPrimitive("slider"))
        }, ::InputNumber)
    }
}

// ---------------------------------------------------------------------------------------------- input_select

class InputSelect(env: AutomationEnv, id: String, config: JsonObject) : Helper(env, id, config) {
    override val entityDomain = "input_select"
    private var options = config.stringList("options")!!
    private var current = options.first()

    override fun start(scope: CoroutineScope, restored: JsonObject?) {
        current = config.string("initial")?.takeIf { it in options } ?: restoredState(restored)?.takeIf { it in options } ?: options.first()
        show()
    }

    private fun show() = publish(current) {
        putJsonArray("options") { options.forEach { add(JsonPrimitive(it)) } }
        put("editable", true)
    }

    override suspend fun service(service: String, data: JsonObject) {
        val i = options.indexOf(current)
        current = when (service) {
            "select_option" -> dataString(data, "option").also { if (it !in options) throw ConfigException("Invalid option '$it' for $entityId") }
            "select_next" -> if (i == options.lastIndex && data.flag("cycle") == false) current else options[(i + 1) % options.size]
            "select_previous" -> if (i == 0 && data.flag("cycle") == false) current else options[(i - 1 + options.size) % options.size]
            "select_first" -> options.first()
            "select_last" -> options.last()
            "set_options" -> {
                val list = data.stringList("options")?.takeIf { it.isNotEmpty() && it.toSet().size == it.size } ?: throw ConfigException("options must be a non-empty list without duplicates")
                options = list
                if (current in list) current else list.first()
            }
            else -> return super.service(service, data)
        }
        show(); onChanged()
    }

    override fun restoreData() = stateDoc(current)

    companion object {
        val TYPE = HelperType("input_select", { "input_select" }, mapOf("input_select" to setOf("select_option", "select_next", "select_previous", "select_first", "select_last", "set_options")), { o ->
            requireName(o)
            val opts = o.stringList("options") ?: throw ConfigException("options is required")
            if (opts.isEmpty() || opts.toSet().size != opts.size) throw ConfigException("options must be a non-empty list without duplicates")
            o.string("initial")?.let { if (it !in opts) throw ConfigException("initial must be one of the options") }
            o
        }, ::InputSelect)
    }
}

// ---------------------------------------------------------------------------------------------- input_text

class InputText(env: AutomationEnv, id: String, config: JsonObject) : Helper(env, id, config) {
    override val entityDomain = "input_text"
    private val min = config.number("min")?.toInt() ?: 0
    private val max = config.number("max")?.toInt() ?: 100
    private val pattern = config.string("pattern")?.let { Regex(it) }
    private var value = ""

    override fun start(scope: CoroutineScope, restored: JsonObject?) {
        value = config.string("initial") ?: restoredState(restored)?.takeIf(::valid) ?: ""
        show()
    }

    private fun valid(v: String) = v.length in min..max && (pattern == null || pattern.matches(v))

    private fun show() = publish(value) {
        put("editable", true); put("min", min); put("max", max)
        put("pattern", config.string("pattern")); put("mode", config.string("mode") ?: "text")
    }

    override suspend fun service(service: String, data: JsonObject) {
        if (service != "set_value") return super.service(service, data)
        val v = dataString(data, "value")
        if (!valid(v)) throw ConfigException("Invalid value for $entityId (length $min-$max${config.string("pattern")?.let { ", pattern $it" } ?: ""})")
        value = v
        show(); onChanged()
    }

    override fun restoreData() = stateDoc(value)

    companion object {
        val TYPE = HelperType("input_text", { "input_text" }, mapOf("input_text" to setOf("set_value")), { o ->
            requireName(o)
            val min = o.number("min") ?: 0.0
            val max = o.number("max") ?: 100.0
            if (min < 0 || max > 255 || min > max) throw ConfigException("min/max must be within 0-255 and min <= max")
            o.string("pattern")?.let { if (it.length > 256) throw ConfigException("pattern too long"); runCatching { Regex(it) }.getOrElse { throw ConfigException("Invalid pattern") } }
            if (o.string("mode") != null && o.string("mode") !in setOf("text", "password")) throw ConfigException("mode must be text or password")
            o
        }, ::InputText)
    }
}

// ---------------------------------------------------------------------------------------------- input_datetime

class InputDatetime(env: AutomationEnv, id: String, config: JsonObject) : Helper(env, id, config) {
    override val entityDomain = "input_datetime"
    private val hasDate = config.flag("has_date") ?: false
    private val hasTime = config.flag("has_time") ?: false
    private var date: LocalDate? = null
    private var time: LocalTime? = null

    override fun start(scope: CoroutineScope, restored: JsonObject?) {
        parseInto(config.string("initial") ?: restoredState(restored))
        if (hasDate && date == null) date = env.now().toLocalDateTime(env.timeZone).date
        if (hasTime && time == null) time = LocalTime(0, 0)
        show()
    }

    private fun parseInto(s: String?) {
        s ?: return
        val t = s.trim().replace('T', ' ')
        when {
            hasDate && hasTime -> runCatching { LocalDateTime.parse(t.replace(' ', 'T')) }.getOrNull()?.let { date = it.date; time = it.time }
            hasDate -> runCatching { LocalDate.parse(t.take(10)) }.getOrNull()?.let { date = it }
            else -> (TimeSpec.parseTime(t.substringAfter(' '))).let { if (it != null) time = it }
        }
    }

    private fun stateString(): String {
        val ts = time?.let { "${it.hour.p2()}:${it.minute.p2()}:${it.second.p2()}" }
        return when { hasDate && hasTime -> "$date $ts"; hasDate -> date.toString(); else -> ts ?: "unknown" }
    }

    private fun show() = publish(stateString()) {
        put("has_date", hasDate); put("has_time", hasTime); put("editable", true)
        date?.takeIf { hasDate }?.let { put("year", it.year); put("month", it.monthNumber); put("day", it.dayOfMonth) }
        time?.takeIf { hasTime }?.let { put("hour", it.hour); put("minute", it.minute); put("second", it.second) }
        val ts: Double? = when {
            hasDate -> (date ?: return@publish).atTime(time ?: LocalTime(0, 0)).toInstant(env.timeZone).epochSeconds.toDouble()
            else -> time?.let { (it.hour * 3600 + it.minute * 60 + it.second).toDouble() }
        }
        put("timestamp", ts)
    }

    override suspend fun service(service: String, data: JsonObject) {
        if (service != "set_datetime") return super.service(service, data)
        val dt = data.string("datetime")
        val d = data.string("date")
        val t = data.string("time")
        val ts = data.number("timestamp")
        when {
            ts != null -> Instant.fromEpochMilliseconds((ts * 1000).toLong()).toLocalDateTime(env.timeZone).let { date = it.date; time = LocalTime(it.hour, it.minute, it.second) }
            dt != null -> runCatching { LocalDateTime.parse(dt.trim().replace(' ', 'T').let { if (it.length == 16) "$it:00" else it }) }.getOrNull()
                ?.let { date = it.date; time = LocalTime(it.hour, it.minute, it.second) } ?: throw ConfigException("Invalid datetime '$dt'")
            d != null || t != null -> {
                d?.let { date = runCatching { LocalDate.parse(it) }.getOrNull() ?: throw ConfigException("Invalid date '$it'") }
                t?.let { time = TimeSpec.parseTime(it) ?: throw ConfigException("Invalid time '$it'") }
            }
            else -> throw ConfigException("set_datetime needs date, time, datetime or timestamp")
        }
        show(); onChanged()
    }

    override fun restoreData() = stateDoc(stateString())

    companion object {
        val TYPE = HelperType("input_datetime", { "input_datetime" }, mapOf("input_datetime" to setOf("set_datetime")), { o ->
            requireName(o)
            if (o.flag("has_date") != true && o.flag("has_time") != true) throw ConfigException("has_date or has_time must be true")
            o.with("has_date" to JsonPrimitive(false), "has_time" to JsonPrimitive(false))
        }, ::InputDatetime)
    }
}

private fun Int.p2() = toString().padStart(2, '0')

// ---------------------------------------------------------------------------------------------- input_button

class InputButton(env: AutomationEnv, id: String, config: JsonObject) : Helper(env, id, config) {
    override val entityDomain = "input_button"
    private var pressed: String = States.UNKNOWN

    override fun start(scope: CoroutineScope, restored: JsonObject?) {
        pressed = restoredState(restored) ?: States.UNKNOWN
        publish(pressed) { put("editable", true) }
    }

    override suspend fun service(service: String, data: JsonObject) {
        if (service != "press") return super.service(service, data)
        pressed = env.now().toString()
        publish(pressed) { put("editable", true) }
        onChanged()
    }

    override fun restoreData() = stateDoc(pressed)

    companion object {
        val TYPE = HelperType("input_button", { "input_button" }, mapOf("input_button" to setOf("press")), { o -> requireName(o); o }, ::InputButton)
    }
}

// ---------------------------------------------------------------------------------------------- counter

class Counter(env: AutomationEnv, id: String, config: JsonObject) : Helper(env, id, config) {
    override val entityDomain = "counter"
    private val initial = config.number("initial")?.toLong() ?: 0
    private var step = config.number("step")?.toLong() ?: 1
    private var minimum = config.number("minimum")?.toLong()
    private var maximum = config.number("maximum")?.toLong()
    private var value = initial

    override fun start(scope: CoroutineScope, restored: JsonObject?) {
        value = if (config.flag("restore") != false) restoredState(restored)?.toLongOrNull() ?: initial else initial
        show()
    }

    private fun show() = publish(value.toString()) {
        put("initial", initial); put("step", step); put("editable", true)
        minimum?.let { put("minimum", it) }; maximum?.let { put("maximum", it) }
    }

    override suspend fun service(service: String, data: JsonObject) {
        val next = when (service) {
            "increment" -> value + step
            "decrement" -> value - step
            "reset" -> initial
            "set_value" -> dataNumber(data, "value").toLong()
            else -> return super.service(service, data)
        }
        if ((minimum != null && next < minimum!!) || (maximum != null && next > maximum!!)) {
            if (service == "set_value") throw ConfigException("Value $next for $entityId is outside ${minimum ?: "-∞"}..${maximum ?: "∞"}")
            return
        }
        value = next
        show(); onChanged()
    }

    override fun restoreData() = stateDoc(value.toString())

    companion object {
        val TYPE = HelperType("counter", { "counter" }, mapOf("counter" to setOf("increment", "decrement", "reset", "set_value")), { o ->
            requireName(o)
            val min = o.number("minimum"); val max = o.number("maximum")
            if (min != null && max != null && min > max) throw ConfigException("minimum must not exceed maximum")
            if ((o.number("step") ?: 1.0) < 1) throw ConfigException("step must be at least 1")
            o.with("initial" to JsonPrimitive(0), "step" to JsonPrimitive(1), "restore" to JsonPrimitive(true))
        }, ::Counter)
    }
}

// ---------------------------------------------------------------------------------------------- timer

class Timer(env: AutomationEnv, id: String, config: JsonObject) : Helper(env, id, config) {
    override val entityDomain = "timer"
    private val configured = TimeSpec.parseDuration(config["duration"]) ?: Duration.ZERO
    private var duration = configured
    private var status = "idle"
    private var remaining: Duration = Duration.ZERO
    private var finishesAt: Instant? = null
    private var job: Job? = null
    private var scope: CoroutineScope? = null

    override fun start(scope: CoroutineScope, restored: JsonObject?) {
        this.scope = scope
        if (config.flag("restore") == true && restored != null) {
            val st = restored.string("state")
            val rem = TimeSpec.parseDuration(restored["remaining"])
            val fin = restored.string("finishes_at")?.let { runCatching { Instant.parse(it) }.getOrNull() }
            duration = TimeSpec.parseDuration(restored["duration"]) ?: configured
            when {
                st == "active" && fin != null -> if (fin > env.now()) run(fin - env.now()) else { finish(fire = true); return }
                st == "paused" && rem != null -> { status = "paused"; remaining = rem }
            }
        }
        show()
    }

    override fun stop() { job?.cancel() }

    private fun show() = publish(status) {
        put("duration", TimeDelta(duration).toString())
        put("editable", true)
        if (status != "idle") put("remaining", TimeDelta(if (status == "active") (finishesAt!! - env.now()).coerceAtLeast(Duration.ZERO) else remaining).toString())
        if (status == "active") put("finishes_at", finishesAt.toString())
        put("restore", config.flag("restore") ?: false)
    }

    private fun event(type: String) = env.bus.fire("timer.$type", buildJsonObject { put("entity_id", entityId) })

    private fun run(left: Duration) {
        job?.cancel()
        status = "active"
        remaining = left
        finishesAt = env.now() + left
        job = scope?.launch {
            delay(left)
            finish(fire = true)
        }
    }

    private fun finish(fire: Boolean) {
        job = null
        status = "idle"; remaining = Duration.ZERO; finishesAt = null
        show(); onChanged()
        if (fire) event("finished")
    }

    override suspend fun service(service: String, data: JsonObject) {
        when (service) {
            "start" -> {
                val d = data["duration"]?.let { TimeSpec.parseDuration(it) ?: throw ConfigException("Invalid duration") }
                val wasActive = status == "active"
                if (d != null) duration = d
                val left = if (status == "paused" && d == null) remaining else duration
                run(left)
                show(); onChanged()
                event(if (wasActive) "restarted" else "started")
            }
            "pause" -> if (status == "active") {
                job?.cancel(); job = null
                remaining = (finishesAt!! - env.now()).coerceAtLeast(Duration.ZERO)
                status = "paused"; finishesAt = null
                show(); onChanged(); event("paused")
            }
            "cancel" -> if (status != "idle") {
                job?.cancel()
                job = null
                status = "idle"; remaining = Duration.ZERO; finishesAt = null
                show(); onChanged(); event("cancelled")
            }
            "finish" -> if (status != "idle") { job?.cancel(); finish(fire = true) }
            "change" -> {
                val d = TimeSpec.parseDuration(data["duration"]) ?: throw ConfigException("duration is required")
                when (status) {
                    "active" -> { val left = finishesAt!! - env.now() + d; if (left <= Duration.ZERO) throw ConfigException("Change would end the timer in the past"); run(left) }
                    "paused" -> { remaining += d; if (remaining <= Duration.ZERO) throw ConfigException("Change would end the timer in the past") }
                    else -> throw ConfigException("Timer is not running")
                }
                show(); onChanged(); event("changed")
            }
            else -> super.service(service, data)
        }
    }

    override fun restoreData() = buildJsonObject {
        put("state", status)
        put("duration", TimeDelta(duration).toString())
        put("remaining", TimeDelta(remaining).toString())
        put("finishes_at", finishesAt?.toString())
    }

    companion object {
        val TYPE = HelperType("timer", { "timer" }, mapOf("timer" to setOf("start", "pause", "cancel", "finish", "change")), { o ->
            requireName(o)
            o["duration"]?.let { TimeSpec.parseDuration(it) ?: throw ConfigException("Invalid duration") }
            o.with("duration" to JsonPrimitive("0:00:00"), "restore" to JsonPrimitive(false))
        }, ::Timer)
    }
}

// ---------------------------------------------------------------------------------------------- schedule

class Schedule(env: AutomationEnv, id: String, config: JsonObject) : Helper(env, id, config) {
    override val entityDomain = "schedule"
    /** Per weekday (0 = Monday): blocks as seconds-of-day [from, to). */
    private val blocks: List<List<Pair<Int, Int>>> = DAYS.map { day ->
        (config[day] as? JsonArray).orEmpty().mapNotNull { b ->
            val o = b as? JsonObject ?: return@mapNotNull null
            secondsOf(o.string("from")) to secondsOf(o.string("to"))
        }.sortedBy { it.first }
    }

    override fun start(scope: CoroutineScope, restored: JsonObject?) {
        update()
        scope.launch {
            while (true) {
                val next = nextEvent() ?: break
                val wait = next - env.now()
                if (wait > Duration.ZERO) delay(minOf(wait, 1.minutes)) else delay(1.seconds)
                update()
            }
        }
    }

    private fun isOn(at: Instant): Boolean {
        val l = at.toLocalDateTime(env.timeZone)
        val s = l.hour * 3600 + l.minute * 60 + l.second
        return blocks[l.dayOfWeek.ordinal].any { (f, t) -> s >= f && s < t }
    }

    private fun nextEvent(): Instant? {
        val now = env.now()
        val on = isOn(now)
        val today = now.toLocalDateTime(env.timeZone).date
        for (d in 0..7) {
            val date = today.plus(d, DateTimeUnit.DAY)
            for ((f, t) in blocks[date.dayOfWeek.ordinal]) for (edge in listOf(f, t)) {
                val at = date.atTime(LocalTime(0, 0)).toInstant(env.timeZone) + edge.seconds
                if (at > now && isOn(at) != on) return at
            }
        }
        return null
    }

    private fun update() {
        val next = nextEvent()
        publish(if (isOn(env.now())) States.ON else States.OFF) {
            put("next_event", next?.toLocalDateTime(env.timeZone)?.toString())
            put("editable", true)
        }
    }

    companion object {
        val DAYS = listOf("monday", "tuesday", "wednesday", "thursday", "friday", "saturday", "sunday")

        private fun secondsOf(s: String?): Int {
            s ?: throw ConfigException("Schedule blocks need from and to")
            if (s.trim().startsWith("24:00")) return 86_400
            val t = TimeSpec.parseTime(s) ?: throw ConfigException("Invalid time '$s'")
            return t.hour * 3600 + t.minute * 60 + t.second
        }

        val TYPE = HelperType("schedule", { "schedule" }, emptyMap(), { o ->
            requireName(o)
            for (day in DAYS) {
                val list = (o[day] as? JsonArray).orEmpty().map { it as? JsonObject ?: throw ConfigException("$day must be a list of {from, to}") }
                val ranges = list.map { secondsOf(it.string("from")) to secondsOf(it.string("to")) }.sortedBy { it.first }
                ranges.forEach { (f, t) -> if (f >= t) throw ConfigException("$day: from must be before to") }
                ranges.zipWithNext().forEach { (a, b) -> if (b.first < a.second) throw ConfigException("$day: blocks overlap") }
            }
            o
        }, ::Schedule)
    }
}
