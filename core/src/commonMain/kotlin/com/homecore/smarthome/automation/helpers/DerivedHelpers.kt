package com.homecore.smarthome.automation.helpers

import com.homecore.smarthome.automation.AutomationEnv
import com.homecore.smarthome.automation.ConfigException
import com.homecore.smarthome.entity.EntityState
import com.homecore.smarthome.entity.StateMachine
import com.homecore.smarthome.entity.States
import com.homecore.smarthome.template.RenderInfo
import com.homecore.smarthome.template.Template
import com.homecore.smarthome.template.TemplateException
import com.homecore.smarthome.template.pyFloat
import com.homecore.smarthome.template.pyStr
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.Instant
import kotlinx.datetime.LocalDate
import kotlinx.datetime.atTime
import kotlinx.datetime.plus
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.math.pow
import kotlin.math.round

private fun numeric(s: EntityState?): Double? = s?.state?.toDoubleOrNull()?.takeIf { it.isFinite() }
private fun unitOf(s: EntityState?): String? = (s?.attributes?.get("unit_of_measurement") as? JsonPrimitive)?.content
private fun roundTo(v: Double, digits: Int): Double { val m = 10.0.pow(digits); return round(v * m) / m }

private fun requireEntity(o: JsonObject, key: String): String {
    val e = o.string(key) ?: throw ConfigException("$key is required")
    if (!StateMachine.isValidEntityId(e)) throw ConfigException("Invalid entity id '$e'")
    return e
}

// ---------------------------------------------------------------------------------------------- template sensor / binary sensor

class TemplateEntity(env: AutomationEnv, id: String, config: JsonObject) : Helper(env, id, config) {
    override val entityDomain = if (config.string("template_type") == "binary_sensor") "binary_sensor" else "sensor"
    private val template = env.template(config.string("state")!!)
    private val availability = config.string("availability")?.let { env.template(it) }
    private var info: RenderInfo? = null
    private val lock = Mutex()

    override fun start(scope: CoroutineScope, restored: JsonObject?) {
        render()
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            env.states.changes.collect { ch ->
                if (ch.entityId == entityId) return@collect
                val i = info
                if (i == null || i.dependsOn(ch.entityId)) lock.withLock { render() }
            }
        }
        scope.launch {
            while (true) {
                val now = env.now()
                delay(Instant.fromEpochSeconds((now.epochSeconds / 60 + 1) * 60) - now)
                if (info?.usesNow != false) lock.withLock { render() }
            }
        }
    }

    private fun render() {
        val result = try {
            if (availability != null && !Template.resultAsBoolean(availability.renderNative(env))) null
            else template.renderWithInfo(env).also { info = it }
        } catch (e: TemplateException) {
            env.warn("Template $entityId: ${e.message}")
            null
        }
        val state = when {
            result == null -> States.UNAVAILABLE
            entityDomain == "binary_sensor" -> if (Template.resultAsBoolean(result.value)) States.ON else States.OFF
            else -> pyStr(result.value).take(255)
        }
        publish(state) {
            config.string("unit_of_measurement")?.let { put("unit_of_measurement", it) }
            config.string("device_class")?.let { put("device_class", it) }
            config.string("state_class")?.let { put("state_class", it) }
        }
    }

    companion object {
        val TYPE = HelperType("template", { o -> if (o.string("template_type") == "binary_sensor") "binary_sensor" else "sensor" }, emptyMap(), { o ->
            requireName(o)
            val t = o.string("template_type") ?: "sensor"
            if (t != "sensor" && t != "binary_sensor") throw ConfigException("template_type must be sensor or binary_sensor")
            val st = o.string("state") ?: throw ConfigException("state (a template) is required")
            try { Template(st).ensureValid(); o.string("availability")?.let { Template(it).ensureValid() } } catch (e: TemplateException) { throw ConfigException("Invalid template: ${e.message}") }
            o.with("template_type" to JsonPrimitive(t))
        }, ::TemplateEntity)
    }
}

// ---------------------------------------------------------------------------------------------- utility_meter

class UtilityMeter(env: AutomationEnv, id: String, config: JsonObject) : Helper(env, id, config) {
    override val entityDomain = "sensor"
    private val source = config.string("source")!!
    private val cycle = config.string("cycle") ?: "none"
    private val net = config.flag("net_consumption") ?: false
    private val deltaValues = config.flag("delta_values") ?: false
    private val resetting = config.flag("periodically_resetting") ?: true
    private var total = 0.0
    private var lastPeriod = 0.0
    private var lastReset: Instant? = null
    private var lastValue: Double? = null
    private val lock = Mutex()

    override fun start(scope: CoroutineScope, restored: JsonObject?) {
        restored?.let {
            total = it.number("total") ?: 0.0
            lastPeriod = it.number("last_period") ?: 0.0
            lastReset = it.string("last_reset")?.let { s -> runCatching { Instant.parse(s) }.getOrNull() }
            lastValue = it.number("last_value")
        }
        if (lastReset == null) lastReset = env.now()
        if (lastValue == null && !deltaValues) lastValue = numeric(env.state(source))
        show()
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            env.states.changes.collect { ch -> if (ch.entityId == source) lock.withLock { consume(ch.newState) } }
        }
        if (cycle != "none") scope.launch {
            while (true) {
                val next = nextReset(env.now())
                delay(next - env.now())
                lock.withLock { reset() }
            }
        }
    }

    private fun consume(s: EntityState?) {
        val v = numeric(s) ?: return
        val delta = when {
            deltaValues -> v
            lastValue == null -> { lastValue = v; return }
            resetting && v < lastValue!! && !net -> v
            else -> v - lastValue!!
        }
        lastValue = v
        if (delta < 0 && !net) return
        total = roundTo(total + delta, 6)
        show(); onChanged()
    }

    private fun reset() {
        lastPeriod = total
        total = 0.0
        lastReset = env.now()
        show(); onChanged()
    }

    private fun show() = publish(pyFloat(total)) {
        put("source", source)
        put("status", "collecting")
        put("last_period", pyFloat(lastPeriod))
        put("last_reset", lastReset?.toString())
        put("meter_period", cycle)
        put("state_class", "total_increasing".takeIf { !net } ?: "total")
        unitOf(env.state(source))?.let { put("unit_of_measurement", it) }
        (env.state(source)?.attributes?.get("device_class") as? JsonPrimitive)?.content?.let { put("device_class", it) }
    }

    /** Start of the next period in local time. */
    fun nextReset(now: Instant): Instant {
        val zone = env.timeZone
        val l = now.toLocalDateTime(zone)
        val today = l.date
        fun at(d: LocalDate, h: Int = 0, m: Int = 0) = d.atTime(h, m).toInstant(zone)
        val candidate = when (cycle) {
            "quarter-hourly" -> at(today, l.hour, (l.minute / 15) * 15).plusMinutes(15)
            "hourly" -> at(today, l.hour).plusMinutes(60)
            "daily" -> at(today.plus(1, DateTimeUnit.DAY))
            "weekly" -> at(today.plus(7 - l.dayOfWeek.ordinal, DateTimeUnit.DAY))
            "monthly" -> at(LocalDate(today.year, today.monthNumber, 1).plus(1, DateTimeUnit.MONTH))
            "quarterly" -> at(LocalDate(today.year, ((today.monthNumber - 1) / 3) * 3 + 1, 1).plus(3, DateTimeUnit.MONTH))
            "yearly" -> at(LocalDate(today.year + 1, 1, 1))
            else -> throw ConfigException("Invalid cycle '$cycle'")
        }
        return candidate
    }

    private fun Instant.plusMinutes(m: Int) = this + kotlin.time.Duration.parse("${m}m")

    override suspend fun service(service: String, data: JsonObject) {
        lock.withLock {
            when (service) {
                "reset" -> reset()
                "calibrate" -> { total = dataNumber(data, "value"); show(); onChanged() }
                else -> super.service(service, data)
            }
        }
    }

    override fun restoreData() = buildJsonObject {
        put("total", total); put("last_period", lastPeriod); put("last_reset", lastReset?.toString()); put("last_value", lastValue)
    }

    companion object {
        val CYCLES = setOf("none", "quarter-hourly", "hourly", "daily", "weekly", "monthly", "quarterly", "yearly")
        val TYPE = HelperType("utility_meter", { "sensor" }, mapOf("utility_meter" to setOf("reset", "calibrate")), { o ->
            requireName(o); requireEntity(o, "source")
            if ((o.string("cycle") ?: "none") !in CYCLES) throw ConfigException("cycle must be one of $CYCLES")
            o.with("cycle" to JsonPrimitive("none"))
        }, ::UtilityMeter)
    }
}

// ---------------------------------------------------------------------------------------------- derivative

class Derivative(env: AutomationEnv, id: String, config: JsonObject) : Helper(env, id, config) {
    override val entityDomain = "sensor"
    private val source = config.string("source")!!
    private val digits = config.number("round")?.toInt() ?: 2
    private val unitTime = config.string("unit_time") ?: "h"
    private val unitSeconds = when (unitTime) { "s" -> 1.0; "min" -> 60.0; "h" -> 3600.0; "d" -> 86_400.0; else -> 3600.0 }
    private var last: Pair<Double, Instant>? = null
    private var value: Double? = null

    override fun start(scope: CoroutineScope, restored: JsonObject?) {
        numeric(env.state(source))?.let { last = it to env.now() }
        show()
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            env.states.changes.collect { ch ->
                if (ch.entityId != source) return@collect
                val v = numeric(ch.newState) ?: return@collect
                val now = env.now()
                val prev = last
                last = v to now
                if (prev != null) {
                    val dt = (now - prev.second).inWholeMilliseconds / 1000.0
                    if (dt > 0) { value = roundTo((v - prev.first) / dt * unitSeconds, digits); show() }
                }
            }
        }
    }

    private fun show() = publish(value?.let(::pyFloat) ?: States.UNKNOWN) {
        put("source", source)
        put("unit_of_measurement", config.string("unit_of_measurement") ?: unitOf(env.state(source))?.let { "$it/$unitTime" })
    }

    companion object {
        val TYPE = HelperType("derivative", { "sensor" }, emptyMap(), { o ->
            requireName(o); requireEntity(o, "source")
            if ((o.string("unit_time") ?: "h") !in setOf("s", "min", "h", "d")) throw ConfigException("unit_time must be s, min, h or d")
            o.with("round" to JsonPrimitive(2), "unit_time" to JsonPrimitive("h"))
        }, ::Derivative)
    }
}

// ---------------------------------------------------------------------------------------------- min_max

class MinMax(env: AutomationEnv, id: String, config: JsonObject) : Helper(env, id, config) {
    override val entityDomain = "sensor"
    private val ids = config.stringList("entity_ids")!!
    private val kind = config.string("type") ?: "max"
    private val digits = config.number("round_digits")?.toInt() ?: 2
    private var lastEntity: String? = null

    override fun start(scope: CoroutineScope, restored: JsonObject?) {
        update()
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            env.states.changes.collect { ch -> if (ch.entityId in ids) { if (numeric(ch.newState) != null) lastEntity = ch.entityId; update() } }
        }
    }

    private fun update() {
        val values = ids.mapNotNull { id -> numeric(env.state(id))?.let { id to it } }
        val nums = values.map { it.second }
        val result: Double? = if (nums.isEmpty()) null else when (kind) {
            "min" -> nums.min()
            "max" -> nums.max()
            "mean" -> nums.average()
            "median" -> nums.sorted().let { s -> if (s.size % 2 == 1) s[s.size / 2] else (s[s.size / 2 - 1] + s[s.size / 2]) / 2 }
            "sum" -> nums.sum()
            "range" -> nums.max() - nums.min()
            "last" -> lastEntity?.let { e -> values.firstOrNull { it.first == e }?.second } ?: nums.last()
            else -> null
        }
        publish(result?.let { pyFloat(roundTo(it, digits)) } ?: States.UNKNOWN) {
            put("type", kind)
            values.minByOrNull { it.second }?.let { put("min_entity_id", it.first) }
            values.maxByOrNull { it.second }?.let { put("max_entity_id", it.first) }
            lastEntity?.let { put("last_entity_id", it) }
            unitOf(ids.firstNotNullOfOrNull { env.state(it) })?.let { put("unit_of_measurement", it) }
        }
    }

    companion object {
        val TYPES = setOf("min", "max", "mean", "median", "last", "range", "sum")
        val TYPE = HelperType("min_max", { "sensor" }, emptyMap(), { o ->
            requireName(o)
            val ids = o.stringList("entity_ids") ?: throw ConfigException("entity_ids is required")
            if (ids.isEmpty()) throw ConfigException("entity_ids must not be empty")
            ids.forEach { if (!StateMachine.isValidEntityId(it)) throw ConfigException("Invalid entity id '$it'") }
            if ((o.string("type") ?: "max") !in TYPES) throw ConfigException("type must be one of $TYPES")
            o.with("type" to JsonPrimitive("max"), "round_digits" to JsonPrimitive(2))
        }, ::MinMax)
    }
}

// ---------------------------------------------------------------------------------------------- threshold

class Threshold(env: AutomationEnv, id: String, config: JsonObject) : Helper(env, id, config) {
    override val entityDomain = "binary_sensor"
    private val source = config.string("entity_id")!!
    private val lower = config.number("lower")
    private val upper = config.number("upper")
    private val hysteresis = config.number("hysteresis") ?: 0.0
    private var position = "unknown"
    private var on: Boolean? = null

    override fun start(scope: CoroutineScope, restored: JsonObject?) {
        update(env.state(source))
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            env.states.changes.collect { ch -> if (ch.entityId == source) update(ch.newState) }
        }
    }

    private fun update(s: EntityState?) {
        val v = numeric(s)
        if (v == null) { position = "unknown"; on = null }
        else when {
            lower != null && upper != null -> when {
                v < lower - hysteresis -> { position = "below"; on = false }
                v > upper + hysteresis -> { position = "above"; on = false }
                v > lower + hysteresis && v < upper - hysteresis -> { position = "in_range"; on = true }
            }
            upper != null -> when {
                v > upper + hysteresis -> { position = "above"; on = true }
                v < upper - hysteresis -> { position = "below"; on = false }
            }
            lower != null -> when {
                v < lower - hysteresis -> { position = "below"; on = true }
                v > lower + hysteresis -> { position = "above"; on = false }
            }
        }
        publish(when (on) { true -> States.ON; false -> States.OFF; null -> States.UNKNOWN }) {
            put("entity_id", source)
            put("hysteresis", hysteresis)
            put("lower", lower); put("upper", upper)
            put("position", position)
            put("sensor_value", v)
            put("type", when { lower != null && upper != null -> "range"; upper != null -> "upper"; else -> "lower" })
            config.string("device_class")?.let { put("device_class", it) }
        }
    }

    companion object {
        val TYPE = HelperType("threshold", { "binary_sensor" }, emptyMap(), { o ->
            requireName(o); requireEntity(o, "entity_id")
            if (o.number("lower") == null && o.number("upper") == null) throw ConfigException("lower or upper is required")
            if ((o.number("hysteresis") ?: 0.0) < 0) throw ConfigException("hysteresis must not be negative")
            o
        }, ::Threshold)
    }
}
