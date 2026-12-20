package com.homecore.smarthome.template

import com.homecore.smarthome.entity.EntityState
import kotlinx.datetime.Instant
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.UtcOffset
import kotlinx.datetime.offsetAt
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlin.math.abs
import kotlin.math.floor
import kotlin.time.Duration
import kotlin.time.Duration.Companion.microseconds

/** Jinja's `Undefined`: renders as "", is falsy, and `is defined` is false. */
object Undefined {
    override fun toString() = ""
}

/** Something with attributes (`states.light`, a state object, a datetime…). */
interface TemplateObject {
    /** The attribute [name], or [Undefined]. */
    fun attr(name: String): Any?
}

/** A callable value (global function or bound method). */
fun interface TemplateFunction {
    fun call(args: List<Any?>, kwargs: Map<String, Any?>): Any?
}

/** `namespace()`: a mutable bag that survives `{% for %}` scopes. */
class Namespace(val values: MutableMap<String, Any?> = LinkedHashMap()) : TemplateObject {
    override fun attr(name: String): Any? = if (name in values) values[name] else Undefined
    override fun toString() = pyRepr(this)
}

/** Python `timedelta`. */
data class TimeDelta(val duration: Duration) : TemplateObject, Comparable<TimeDelta> {
    override fun attr(name: String): Any? = when (name) {
        "days" -> floor(duration.inWholeMicroseconds / 86_400_000_000.0).toLong()
        "seconds" -> (Math2.floorMod(duration.inWholeMicroseconds, 86_400_000_000L) / 1_000_000)
        "microseconds" -> Math2.floorMod(duration.inWholeMicroseconds, 1_000_000L)
        "total_seconds" -> TemplateFunction { _, _ -> duration.inWholeMicroseconds / 1_000_000.0 }
        else -> Undefined
    }
    override fun compareTo(other: TimeDelta) = duration.compareTo(other.duration)
    override fun toString(): String {
        val totalUs = duration.inWholeMicroseconds
        val days = Math2.floorDiv(totalUs, 86_400_000_000L)
        val rest = totalUs - days * 86_400_000_000L
        val secs = rest / 1_000_000
        val us = rest % 1_000_000
        val hms = "${secs / 3600}:${(secs / 60 % 60).toString().padStart(2, '0')}:${(secs % 60).toString().padStart(2, '0')}" +
            if (us != 0L) "." + us.toString().padStart(6, '0') else ""
        return if (days != 0L) "$days day${if (abs(days) != 1L) "s" else ""}, $hms" else hms
    }
}

/** A timezone-aware Python `datetime` in [zone]. */
data class TemplateDateTime(val instant: Instant, val zone: TimeZone) : TemplateObject, Comparable<TemplateDateTime> {
    val local: LocalDateTime by lazy { instant.toLocalDateTime(zone) }
    val offset: UtcOffset by lazy { zone.offsetAt(instant) }

    override fun attr(name: String): Any? = when (name) {
        "year" -> local.year.toLong()
        "month" -> local.monthNumber.toLong()
        "day" -> local.dayOfMonth.toLong()
        "hour" -> local.hour.toLong()
        "minute" -> local.minute.toLong()
        "second" -> local.second.toLong()
        "microsecond" -> (local.nanosecond / 1000).toLong()
        "tzinfo" -> zone.id
        "weekday" -> TemplateFunction { _, _ -> (local.dayOfWeek.ordinal).toLong() }
        "isoweekday" -> TemplateFunction { _, _ -> (local.dayOfWeek.ordinal + 1).toLong() }
        "isoformat" -> TemplateFunction { _, _ -> isoFormat('T') }
        "timestamp" -> TemplateFunction { _, _ -> instant.toEpochMilliseconds() / 1000.0 }
        "date" -> TemplateFunction { _, _ -> local.date.toString() }
        "time" -> TemplateFunction { _, _ -> local.time.toString() }
        "strftime" -> TemplateFunction { a, _ -> strftime(this, a.firstOrNull()?.let(::pyStr) ?: "") }
        "replace" -> TemplateFunction { _, kw ->
            fun f(k: String, d: Int) = kw[k]?.let { toLongStrict(it).toInt() } ?: d
            val l = LocalDateTime(
                f("year", local.year), f("month", local.monthNumber), f("day", local.dayOfMonth),
                f("hour", local.hour), f("minute", local.minute), f("second", local.second),
                kw["microsecond"]?.let { toLongStrict(it).toInt() * 1000 } ?: local.nanosecond,
            )
            TemplateDateTime(l.toInstant(zone), zone)
        }
        "astimezone" -> TemplateFunction { a, _ -> a.firstOrNull()?.let { TemplateDateTime(instant, TimeZone.of(pyStr(it))) } ?: this }
        else -> Undefined
    }

    fun isoFormat(sep: Char): String {
        val l = local
        val base = "${l.date}$sep${l.hour.pad2()}:${l.minute.pad2()}:${l.second.pad2()}" +
            if (l.nanosecond / 1000 != 0) "." + (l.nanosecond / 1000).toString().padStart(6, '0') else ""
        val off = offset.totalSeconds
        val sign = if (off < 0) '-' else '+'
        val a = abs(off)
        return "$base$sign${(a / 3600).pad2()}:${(a / 60 % 60).pad2()}"
    }

    override fun compareTo(other: TemplateDateTime) = instant.compareTo(other.instant)
    override fun toString() = isoFormat(' ')
}

private fun Int.pad2() = toString().padStart(2, '0')

/** An entity state as templates see it (`states.light.kitchen`, `trigger.to_state`). */
class TemplateState(val state: EntityState, private val zone: TimeZone, private val onAccess: (String) -> Unit = {}) : TemplateObject {
    override fun attr(name: String): Any? {
        onAccess(state.entityId)
        return when (name) {
            "state" -> state.state
            "entity_id" -> state.entityId
            "domain" -> state.domain
            "object_id" -> state.objectId
            "name" -> (state.attributes["friendly_name"] as? JsonPrimitive)?.content ?: state.objectId.replace('_', ' ')
            "attributes" -> AttributesView(state.attributes)
            "last_changed" -> TemplateDateTime(state.lastChanged, zone)
            "last_updated" -> TemplateDateTime(state.lastUpdated, zone)
            "last_reported" -> TemplateDateTime(state.lastUpdated, zone)
            "context" -> mapOf("id" to state.context.id, "user_id" to state.context.userId, "parent_id" to state.context.parentId)
            "state_with_unit" -> state.state + ((state.attributes["unit_of_measurement"] as? JsonPrimitive)?.content?.let { " $it" } ?: "")
            else -> Undefined
        }
    }

    override fun equals(other: Any?) = other is TemplateState && other.state == state
    override fun hashCode() = state.hashCode()
    override fun toString() = "<template TemplateState(<state ${state.entityId}=${state.state}; ${
        state.attributes.entries.joinToString(", ") { "${it.key}=${pyStr(jsonToValue(it.value))}" }
    } @ ${TemplateDateTime(state.lastChanged, zone)}>)>"
}

/** `state.attributes`: dict-like, also `.brightness` attribute access. */
class AttributesView(val attributes: JsonObject) : TemplateObject {
    override fun attr(name: String): Any? = when (name) {
        "get" -> TemplateFunction { a, _ -> attributes[pyStr(a.getOrNull(0))]?.let(::jsonToValue) ?: a.getOrNull(1) }
        "items" -> TemplateFunction { _, _ -> attributes.map { listOf(it.key, jsonToValue(it.value)) } }
        "keys" -> TemplateFunction { _, _ -> attributes.keys.toList() }
        "values" -> TemplateFunction { _, _ -> attributes.values.map(::jsonToValue) }
        else -> attributes[name]?.let(::jsonToValue) ?: Undefined
    }
    fun asMap(): Map<String, Any?> = attributes.mapValues { jsonToValue(it.value) }
    override fun toString() = pyRepr(asMap())
}

// ---------------------------------------------------------------------------------------------- conversions

/** JSON → template value (numbers become Long when integral and written without a fraction). */
fun jsonToValue(e: JsonElement?): Any? = when (e) {
    null, JsonNull -> null
    is JsonPrimitive -> when {
        e.isString -> e.content
        e.booleanOrNull != null -> e.booleanOrNull
        e.longOrNull != null && '.' !in e.content && 'e' !in e.content && 'E' !in e.content -> e.longOrNull
        else -> e.doubleOrNull ?: e.content
    }
    is JsonArray -> e.map(::jsonToValue)
    is JsonObject -> e.mapValues { jsonToValue(it.value) }
}

/** Template value → JSON (datetimes as ISO strings, states as their HA dict, unknown objects as strings). */
fun valueToJson(v: Any?): JsonElement = jsonAt(v, 0)

/** Serialises [v]; a value nested deeper than [MAX_VALUE_DEPTH] (a cycle through a namespace) is an error. */
private fun jsonAt(v: Any?, depth: Int): JsonElement {
    if (depth > MAX_VALUE_DEPTH) throw TemplateException("Value nested too deeply to serialise")
    return when (v) {
    null, Undefined -> JsonNull
    is JsonElement -> v
    is Boolean -> JsonPrimitive(v)
    is Long -> JsonPrimitive(v)
    is Int -> JsonPrimitive(v.toLong())
    is Double -> if (v.isFinite()) JsonPrimitive(v) else JsonPrimitive(pyStr(v))
    is Number -> JsonPrimitive(v.toDouble())
    is String -> JsonPrimitive(v)
    is List<*> -> JsonArray(v.map { jsonAt(it, depth + 1) })
    is Map<*, *> -> JsonObject(v.entries.associate { pyStr(it.key) to jsonAt(it.value, depth + 1) })
    is TemplateDateTime -> JsonPrimitive(v.isoFormat('T'))
    is TimeDelta -> JsonPrimitive(v.toString())
    is AttributesView -> v.attributes
    is TemplateState -> JsonObject(mapOf(
        "entity_id" to JsonPrimitive(v.state.entityId),
        "state" to JsonPrimitive(v.state.state),
        "attributes" to v.state.attributes,
        "last_changed" to JsonPrimitive(v.state.lastChanged.toString()),
        "last_updated" to JsonPrimitive(v.state.lastUpdated.toString()),
    ))
    is Namespace -> jsonAt(v.values, depth + 1)
    else -> JsonPrimitive(v.toString())
    }
}

/** Deepest nesting of lists, mappings and namespaces that printing or serialising follows. */
private const val MAX_VALUE_DEPTH = 64

// ---------------------------------------------------------------------------------------------- python-ish semantics

internal object Math2 {
    fun floorMod(a: Long, b: Long): Long = ((a % b) + b) % b
    fun floorDiv(a: Long, b: Long): Long = Math2Impl.floorDiv(a, b)
}

private object Math2Impl {
    fun floorDiv(a: Long, b: Long): Long {
        val q = a / b
        return if ((a % b != 0L) && ((a < 0) != (b < 0))) q - 1 else q
    }
}

fun truthy(v: Any?): Boolean = when (v) {
    null, Undefined -> false
    is Boolean -> v
    is Long -> v != 0L
    is Int -> v != 0
    is Double -> v != 0.0
    is String -> v.isNotEmpty()
    is Collection<*> -> v.isNotEmpty()
    is Map<*, *> -> v.isNotEmpty()
    is TimeDelta -> v.duration != Duration.ZERO
    else -> true
}

/** Python `str()`. */
fun pyStr(v: Any?): String = when (v) {
    null -> "None"
    Undefined -> ""
    is Boolean -> if (v) "True" else "False"
    is Double -> pyFloat(v)
    is String -> v
    is List<*>, is Map<*, *>, is Namespace -> pyRepr(v)
    else -> v.toString()
}

/** Python `repr()`. */
fun pyRepr(v: Any?): String = reprAt(v, 0)

private fun reprAt(v: Any?, depth: Int): String {
    if (depth > MAX_VALUE_DEPTH) throw TemplateException("Value nested too deeply to print")
    return when (v) {
        is String -> "'" + v.replace("\\", "\\\\").replace("'", "\\'") + "'"
        is List<*> -> v.joinToString(", ", "[", "]") { reprAt(it, depth + 1) }
        is Map<*, *> -> v.entries.joinToString(", ", "{", "}") { "${reprAt(it.key, depth + 1)}: ${reprAt(it.value, depth + 1)}" }
        is Namespace -> "<Namespace ${v.values.entries.joinToString { "${it.key}=${reprAt(it.value, depth + 1)}" }}>"
        else -> pyStr(v)
    }
}

/** Python float formatting (`21.0`, `0.1`, `1e+16`) on every platform. */
/** Plain decimal ("10000000000000000.0", "0.00001") → "1.0e16" / "1.0e-5" (JS/wasm print large values plainly). */
private fun toScientific(plain: String): String {
    val neg = plain.startsWith("-")
    val body = plain.removePrefix("-")
    val intPart = body.substringBefore('.')
    val frac = body.substringAfter('.', "")
    val all = (intPart + frac)
    val lead = all.indexOfFirst { it != '0' }
    if (lead < 0) return plain + "e0"
    val exp = intPart.length - 1 - lead
    val digits = all.substring(lead).trimEnd('0').ifEmpty { "0" }
    val mant = digits.first() + "." + digits.drop(1).ifEmpty { "0" }
    return (if (neg) "-" else "") + mant + "e" + exp
}

fun pyFloat(v: Double): String {
    if (v.isNaN()) return "nan"
    if (v.isInfinite()) return if (v > 0) "inf" else "-inf"
    val a = abs(v)
    if (a != 0.0 && (a >= 1e16 || a < 1e-4)) {
        val s = v.toString().replace("E", "e").let { if ('e' in it) it else toScientific(it) }
        val (m, e) = s.split('e')
        val exp = e.toInt()
        val mant = if (m.endsWith(".0")) m.dropLast(2) else m
        return mant + "e" + (if (exp < 0) "-" else "+") + abs(exp).toString().padStart(2, '0')
    }
    if (v == floor(v) && a < 1e16) return v.toLong().toString() + ".0"
    val s = v.toString()
    if ('e' !in s && 'E' !in s) return s
    // JVM prints 1.2345E7; expand to plain decimal.
    val (m, e) = s.replace("E", "e").split('e')
    val exp = e.toInt()
    val neg = m.startsWith("-")
    val digits = m.removePrefix("-")
    val intPart = digits.substringBefore('.')
    val frac = digits.substringAfter('.', "")
    val all = intPart + frac
    val point = intPart.length + exp
    val out = when {
        point <= 0 -> "0." + "0".repeat(-point) + all
        point >= all.length -> all + "0".repeat(point - all.length) + ".0"
        else -> all.substring(0, point) + "." + all.substring(point)
    }.trimStart('0').let { if (it.startsWith(".")) "0$it" else it }
    return (if (neg) "-" else "") + out
}

fun isNumber(v: Any?) = (v is Long || v is Int || v is Double) && v !is Boolean

fun toDoubleOrNull(v: Any?): Double? = when (v) {
    is Long -> v.toDouble()
    is Int -> v.toDouble()
    is Double -> v
    is Boolean -> if (v) 1.0 else 0.0
    is String -> v.trim().takeIf { it.isNotEmpty() }?.let { s -> s.toDoubleOrNull()?.takeIf { !s.contains("Infinity") && !s.contains("NaN") } }
    else -> null
}

fun toLongOrNull(v: Any?): Long? = when (v) {
    is Long -> v
    is Int -> v.toLong()
    is Double -> if (v.isFinite()) v.toLong() else null
    is Boolean -> if (v) 1 else 0
    is String -> v.trim().let { s -> s.toLongOrNull() ?: toDoubleOrNull(s)?.takeIf { it.isFinite() }?.toLong() }
    else -> null
}

internal fun toLongStrict(v: Any?): Long = toLongOrNull(v) ?: throw TemplateException("Expected an integer, got ${pyRepr(v)}")

internal fun microsToDuration(us: Long): Duration = us.microseconds

// ---------------------------------------------------------------------------------------------- strftime

private val DAY_NAMES = listOf("Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday", "Sunday")
private val MONTH_NAMES = listOf("January", "February", "March", "April", "May", "June", "July", "August", "September", "October", "November", "December")

internal fun strftime(dt: TemplateDateTime, fmt: String): String {
    val l = dt.local
    val sb = StringBuilder()
    var i = 0
    while (i < fmt.length) {
        val c = fmt[i]
        if (c != '%' || i + 1 >= fmt.length) { sb.append(c); i++; continue }
        val code = fmt[i + 1]
        i += 2
        sb.append(when (code) {
            'Y' -> l.year.toString()
            'y' -> (l.year % 100).pad2()
            'm' -> l.monthNumber.pad2()
            'd' -> l.dayOfMonth.pad2()
            'H' -> l.hour.pad2()
            'I' -> ((l.hour + 11) % 12 + 1).pad2()
            'M' -> l.minute.pad2()
            'S' -> l.second.pad2()
            'f' -> (l.nanosecond / 1000).toString().padStart(6, '0')
            'p' -> if (l.hour < 12) "AM" else "PM"
            'a' -> DAY_NAMES[l.dayOfWeek.ordinal].take(3)
            'A' -> DAY_NAMES[l.dayOfWeek.ordinal]
            'b' -> MONTH_NAMES[l.monthNumber - 1].take(3)
            'B' -> MONTH_NAMES[l.monthNumber - 1]
            'j' -> l.dayOfYear.toString().padStart(3, '0')
            'w' -> ((l.dayOfWeek.ordinal + 1) % 7).toString()
            'u' -> (l.dayOfWeek.ordinal + 1).toString()
            'z' -> dt.isoFormat('T').takeLast(6).replace(":", "")
            'Z' -> dt.zone.id
            'e' -> l.dayOfMonth.toString().padStart(2, ' ')
            '%' -> "%"
            else -> "%$code"
        })
    }
    return sb.toString()
}
