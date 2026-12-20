package com.homecore.smarthome.template

import kotlinx.datetime.Instant
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atTime
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.pow
import kotlin.math.round
import kotlin.math.sqrt
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

private const val MAX_REGEX = 256

/** Arithmetic and comparison with Python semantics. */
internal object Ops {
    fun binary(ev: Evaluator, op: String, a: Any?, b: Any?): Any? {
        if (op == "~") { val x = pyStr(a); val y = pyStr(b); ev.checkLength(x.length.toLong() + y.length); return x + y }
        if (a is TemplateDateTime || b is TemplateDateTime || a is TimeDelta || b is TimeDelta) return timeMath(op, a, b)
        if (op == "+") {
            if (a is String && b is String) { ev.checkLength(a.length.toLong() + b.length); return a + b }
            if (a is List<*> && b is List<*>) { if (a.size.toLong() + b.size > ev.limits.maxItems) throw TemplateException("List too long"); return a + b }
        }
        if (op == "*") {
            // Checked by division so that a huge multiplier cannot overflow Long (or Int) before the check.
            if (a is String && b is Long) {
                val n = b.coerceAtLeast(0)
                if (a.isEmpty() || n == 0L) return ""
                if (n > ev.limits.maxOutput / a.length) throw TemplateException("Template output too long (more than ${ev.limits.maxOutput} characters)")
                return a.repeat(n.toInt())
            }
            if (a is List<*> && b is Long) {
                val n = b.coerceAtLeast(0)
                if (a.isEmpty() || n == 0L) return emptyList<Any?>()
                if (n > ev.limits.maxItems / a.size) throw TemplateException("List too long")
                return (0 until n.toInt()).flatMap { a }
            }
        }
        val x = num(a, op)
        val y = num(b, op)
        val ints = x is Long && y is Long
        return when (op) {
            "+" -> if (ints) (x as Long) + (y as Long) else x.toDouble() + y.toDouble()
            "-" -> if (ints) (x as Long) - (y as Long) else x.toDouble() - y.toDouble()
            "*" -> if (ints) (x as Long) * (y as Long) else x.toDouble() * y.toDouble()
            "/" -> { if (y.toDouble() == 0.0) throw TemplateException("division by zero"); x.toDouble() / y.toDouble() }
            "//" -> {
                if (y.toDouble() == 0.0) throw TemplateException("division by zero")
                if (ints) Math2.floorDiv(x as Long, y as Long) else floor(x.toDouble() / y.toDouble())
            }
            "%" -> {
                if (y.toDouble() == 0.0) throw TemplateException("modulo by zero")
                if (ints) Math2.floorMod(x as Long, y as Long) else { val m = x.toDouble() % y.toDouble(); if (m != 0.0 && (m < 0) != (y.toDouble() < 0)) m + y.toDouble() else m }
            }
            "**" -> {
                if (ints && (y as Long) >= 0) {
                    if (y > 64) throw TemplateException("Exponent too large")
                    var r = 1L; repeat(y.toInt()) { r *= (x as Long) }; r
                } else x.toDouble().pow(y.toDouble())
            }
            else -> throw TemplateException("Unknown operator $op")
        }
    }

    private fun num(v: Any?, op: String): Number = when (v) {
        is Long -> v
        is Int -> v.toLong()
        is Double -> v
        is Boolean -> if (v) 1L else 0L
        else -> throw TemplateException("Unsupported operand for $op: ${typeName(v)}")
    }

    private fun timeMath(op: String, a: Any?, b: Any?): Any? = when {
        a is TemplateDateTime && b is TimeDelta && op == "+" -> TemplateDateTime(a.instant + b.duration, a.zone)
        a is TimeDelta && b is TemplateDateTime && op == "+" -> TemplateDateTime(b.instant + a.duration, b.zone)
        a is TemplateDateTime && b is TimeDelta && op == "-" -> TemplateDateTime(a.instant - b.duration, a.zone)
        a is TemplateDateTime && b is TemplateDateTime && op == "-" -> TimeDelta(a.instant - b.instant)
        a is TimeDelta && b is TimeDelta && op == "+" -> TimeDelta(a.duration + b.duration)
        a is TimeDelta && b is TimeDelta && op == "-" -> TimeDelta(a.duration - b.duration)
        a is TimeDelta && isNumber(b) && op == "*" -> TimeDelta(a.duration * toDoubleOrNull(b)!!)
        a is TimeDelta && isNumber(b) && op == "/" -> TimeDelta(a.duration / toDoubleOrNull(b)!!)
        a is TimeDelta && b is TimeDelta && op == "/" -> a.duration / b.duration
        else -> throw TemplateException("Unsupported operand types for $op: ${typeName(a)} and ${typeName(b)}")
    }

    fun equal(a: Any?, b: Any?): Boolean = when {
        a === b -> true
        a == null || b == null -> false
        isNumber(a) && isNumber(b) -> toDoubleOrNull(a) == toDoubleOrNull(b)
        a is Boolean && isNumber(b) -> (if (a) 1.0 else 0.0) == toDoubleOrNull(b)
        b is Boolean && isNumber(a) -> (if (b) 1.0 else 0.0) == toDoubleOrNull(a)
        a is List<*> && b is List<*> -> a.size == b.size && a.indices.all { equal(a[it], b[it]) }
        else -> a == b
    }

    fun compare(op: String, a: Any?, b: Any?): Boolean = when (op) {
        "==" -> equal(a, b)
        "!=" -> !equal(a, b)
        "in" -> contains(b, a)
        "not in" -> !contains(b, a)
        else -> {
            val c = order(a, b)
            when (op) { "<" -> c < 0; ">" -> c > 0; "<=" -> c <= 0; ">=" -> c >= 0; else -> throw TemplateException("Unknown operator $op") }
        }
    }

    fun order(a: Any?, b: Any?): Int = when {
        (isNumber(a) || a is Boolean) && (isNumber(b) || b is Boolean) -> toDoubleOrNull(a)!!.compareTo(toDoubleOrNull(b)!!)
        a is String && b is String -> a.compareTo(b)
        a is TemplateDateTime && b is TemplateDateTime -> a.compareTo(b)
        a is TimeDelta && b is TimeDelta -> a.compareTo(b)
        a is List<*> && b is List<*> -> {
            var r = 0
            for (i in 0 until minOf(a.size, b.size)) { r = order(a[i], b[i]); if (r != 0) break }
            if (r == 0) a.size.compareTo(b.size) else r
        }
        else -> throw TemplateException("'<' not supported between ${typeName(a)} and ${typeName(b)}")
    }

    fun contains(container: Any?, item: Any?): Boolean = when (container) {
        is String -> item is String && item in container
        is List<*> -> container.any { equal(it, item) }
        is Map<*, *> -> container.containsKey(pyStr(item))
        is AttributesView -> pyStr(item) in container.attributes
        null, Undefined -> false
        else -> throw TemplateException("Argument of type ${typeName(container)} is not iterable")
    }
}

/** Global functions, filters, tests and methods. */
internal object Builtins {
    private fun fn(f: (List<Any?>, Map<String, Any?>) -> Any?) = TemplateFunction(f)
    private fun arg(a: List<Any?>, kw: Map<String, Any?>, i: Int, name: String): Any? = if (name in kw) kw[name] else a.getOrElse(i) { NONE }
    private val NONE = Any()
    private fun has(v: Any?) = v !== NONE

    /** Number of items of `range(start, stop, step)`; a span that overflows Long is an error, never a wrap-around. */
    internal fun rangeCount(start: Long, stop: Long, step: Long): Long {
        if (step == Long.MIN_VALUE) throw TemplateException("range() step out of range")
        val up = step > 0
        val lo = if (up) start else stop
        val hi = if (up) stop else start
        if (lo >= hi) return 0L
        val span = hi - lo
        if (((hi xor lo) and (hi xor span)) < 0) throw TemplateException("range() too large")
        return (span - 1) / (if (up) step else -step) + 1
    }

    /** Non-overlapping occurrences of [sub] in [s], as Python's `str.count` (an empty [sub] counts every gap). */
    fun countOccurrences(ev: Evaluator, s: String, sub: String): Long {
        if (sub.isEmpty()) return s.length + 1L
        var n = 0L
        var i = s.indexOf(sub)
        while (i >= 0) { ev.tick(); n++; i = s.indexOf(sub, i + sub.length) }
        return n
    }

    /** `s.replace(old, new)`; the result length is known (and checked) before the string is built. */
    fun replaceChecked(ev: Evaluator, s: String, old: String, new: String): String {
        val occurrences = countOccurrences(ev, s, old)
        ev.checkLength(s.length + occurrences * (new.length - old.length))
        return s.replace(old, new)
    }

    /** `sep.join(parts)` with the length checked before building. */
    fun joinChecked(ev: Evaluator, parts: List<String>, sep: String): String {
        var size = sep.length.toLong() * (parts.size - 1).coerceAtLeast(0)
        for (p in parts) { ev.tick(); size += p.length }
        ev.checkLength(size)
        return parts.joinToString(sep)
    }

    /**
     * Expands a replacement string the way Java/Python regex replacement does: `$n` is group n, `\x` is a literal
     * `x`. (Common Kotlin has no `MatchResult.result`.) Unmatched groups are empty.
     */
    private fun expandReplacement(m: MatchResult, replacement: String): String {
        val sb = StringBuilder()
        var i = 0
        while (i < replacement.length) {
            val c = replacement[i]
            when {
                c == '\\' && i + 1 < replacement.length -> { sb.append(replacement[i + 1]); i += 2 }
                c == '$' && i + 1 < replacement.length && replacement[i + 1].isDigit() -> {
                    var group = replacement[i + 1] - '0'
                    var j = i + 2
                    while (j < replacement.length && replacement[j].isDigit() && group * 10 + (replacement[j] - '0') < m.groupValues.size) {
                        group = group * 10 + (replacement[j] - '0')
                        j++
                    }
                    if (group >= m.groupValues.size) throw TemplateException("No group $group in the regex")
                    sb.append(m.groupValues[group])
                    i = j
                }
                c == '$' || c == '\\' -> throw TemplateException("Illegal replacement '$replacement'")
                else -> { sb.append(c); i++ }
            }
        }
        return sb.toString()
    }

    /** Regex replacement that stops as soon as the output (so far plus the untouched tail) exceeds the limit. */
    fun regexReplaceChecked(ev: Evaluator, re: Regex, s: String, replacement: String): String {
        val out = StringBuilder()
        var last = 0
        for (m in re.findAll(s)) {
            ev.tick()
            val expanded = expandReplacement(m, replacement)
            val gapEnd = m.range.first
            ev.checkLength(out.length.toLong() + (gapEnd - last) + expanded.length + (s.length - (m.range.last + 1)))
            out.append(s, last, gapEnd).append(expanded)
            last = m.range.last + 1
        }
        out.append(s, last, s.length)
        return out.toString()
    }

    fun global(ev: Evaluator, name: String): Any? = when (name) {
        "states" -> StatesObject(ev)
        "is_state" -> fn { a, _ ->
            val s = ev.stateOf(pyStr(a.getOrNull(0)))
            s != null && when (val v = a.getOrNull(1)) { is List<*> -> v.any { pyStr(it) == s.state }; else -> pyStr(v) == s.state }
        }
        "state_attr" -> fn { a, _ -> ev.stateOf(pyStr(a.getOrNull(0)))?.attributes?.get(pyStr(a.getOrNull(1)))?.let(::jsonToValue) }
        "is_state_attr" -> fn { a, _ ->
            val v = ev.stateOf(pyStr(a.getOrNull(0)))?.attributes?.get(pyStr(a.getOrNull(1)))?.let(::jsonToValue)
            v != null && Ops.equal(v, a.getOrNull(2))
        }
        "has_value" -> fn { a, _ -> ev.stateOf(pyStr(a.getOrNull(0)))?.state.let { it != null && it != "unknown" && it != "unavailable" } }
        "expand" -> fn { a, _ ->
            a.flatMap { x -> if (x is List<*>) x else listOf(x) }.mapNotNull { x ->
                when (x) { is TemplateState -> x; else -> ev.stateOf(pyStr(x))?.let { ev.templateState(it) } }
            }.distinctBy { it.state.entityId }.sortedBy { it.state.entityId }
        }
        "now" -> fn { _, _ -> ev.now() }
        "utcnow" -> fn { _, _ -> ev.now().let { TemplateDateTime(it.instant, TimeZone.UTC) } }
        "today_at" -> fn { a, _ ->
            val now = ev.now()
            val t = parseTimeOfDay(a.getOrNull(0)?.let(::pyStr) ?: "00:00") ?: throw TemplateException("today_at: invalid time")
            TemplateDateTime(now.local.date.atTime(t).toInstant(now.zone), now.zone)
        }
        "as_timestamp" -> fn { a, kw -> asTimestamp(ev, a.getOrNull(0)) ?: defaultOr(arg(a, kw, 1, "default"), "as_timestamp", a.getOrNull(0)) }
        "as_datetime" -> fn { a, kw -> asDatetime(ev, a.getOrNull(0)) ?: defaultOr(arg(a, kw, 1, "default"), "as_datetime", a.getOrNull(0)) }
        "as_local" -> fn { a, _ -> (a.getOrNull(0) as? TemplateDateTime)?.let { TemplateDateTime(it.instant, ev.host.timeZone) } ?: throw TemplateException("as_local needs a datetime") }
        "strptime" -> fn { a, kw -> asDatetime(ev, a.getOrNull(0)) ?: defaultOr(arg(a, kw, 2, "default"), "strptime", a.getOrNull(0)) }
        "timedelta" -> fn { a, kw ->
            fun g(k: String, i: Int) = toDoubleOrNull(kw[k] ?: a.getOrNull(i)) ?: 0.0
            TimeDelta(g("days", 0).days + g("seconds", 1).seconds + g("microseconds", 2).let { (it / 1000).milliseconds } +
                g("milliseconds", 3).milliseconds + g("minutes", 4).minutes + g("hours", 5).hours + (g("weeks", 6) * 7).days)
        }
        "float" -> fn { a, kw -> filter(ev, "float", a.getOrNull(0), a.drop(1), kw) }
        "int" -> fn { a, kw -> filter(ev, "int", a.getOrNull(0), a.drop(1), kw) }
        "bool" -> fn { a, kw -> filter(ev, "bool", a.getOrNull(0), a.drop(1), kw) }
        "round" -> fn { a, kw -> filter(ev, "round", a.getOrNull(0), a.drop(1), kw) }
        "abs" -> fn { a, kw -> filter(ev, "abs", a.getOrNull(0), a.drop(1), kw) }
        "min" -> fn { a, kw -> filter(ev, "min", if (a.size == 1) a[0] else a, emptyList(), kw) }
        "max" -> fn { a, kw -> filter(ev, "max", if (a.size == 1) a[0] else a, emptyList(), kw) }
        "range" -> fn { a, _ ->
            val n = a.map(::toLongStrict)
            val (start, stop, step) = when (n.size) { 1 -> Triple(0L, n[0], 1L); 2 -> Triple(n[0], n[1], 1L); 3 -> Triple(n[0], n[1], n[2]); else -> throw TemplateException("range() takes 1 to 3 arguments") }
            if (step == 0L) throw TemplateException("range() step must not be zero")
            val count = rangeCount(start, stop, step)
            if (count > ev.limits.maxItems) throw TemplateException("range() too large (more than ${ev.limits.maxItems} items)")
            (0 until count.toInt()).map { start + it * step }
        }
        "namespace" -> fn { _, kw -> Namespace(LinkedHashMap(kw)) }
        "dict" -> fn { a, kw -> LinkedHashMap<String, Any?>().apply { (a.firstOrNull() as? Map<*, *>)?.forEach { put(pyStr(it.key), it.value) }; putAll(kw) } }
        "iif" -> fn { a, _ ->
            val c = a.getOrNull(0)
            when { c == null || c == Undefined -> a.getOrElse(3) { a.getOrNull(2) }; truthy(c) -> a.getOrElse(1) { true }; else -> a.getOrElse(2) { false } }
        }
        "is_number" -> fn { a, _ -> isNumeric(a.getOrNull(0)) }
        "zip" -> fn { a, _ -> val lists = a.map { ev.iterate(it) }; if (lists.isEmpty()) emptyList<Any?>() else (0 until lists.minOf { it.size }).map { i -> lists.map { it[i] } } }
        "pi" -> kotlin.math.PI
        "e" -> kotlin.math.E
        else -> null
    }

    private fun defaultOr(default: Any?, name: String, value: Any?): Any? =
        if (has(default)) default else throw TemplateException("$name got invalid input '${pyStr(value)}' and no default was specified")

    fun isNumeric(v: Any?): Boolean = when (v) {
        is Boolean -> false
        is Long, is Int -> true
        is Double -> v.isFinite()
        is String -> toDoubleOrNull(v)?.isFinite() == true
        else -> false
    }

    fun asTimestamp(ev: Evaluator, v: Any?): Double? = when (v) {
        is TemplateDateTime -> v.instant.toEpochMilliseconds() / 1000.0
        is Long, is Double -> toDoubleOrNull(v)
        is String -> toDoubleOrNull(v) ?: parseDateTime(v, ev.host.timeZone)?.let { it.toEpochMilliseconds() / 1000.0 }
        else -> null
    }

    fun asDatetime(ev: Evaluator, v: Any?): TemplateDateTime? = when (v) {
        is TemplateDateTime -> v
        is Long, is Double -> TemplateDateTime(Instant.fromEpochMilliseconds((toDoubleOrNull(v)!! * 1000).toLong()), TimeZone.UTC)
        is String -> parseDateTime(v, TimeZone.UTC)?.let { TemplateDateTime(it, if (hasOffset(v)) ev.host.timeZone else TimeZone.UTC) }
        else -> null
    }

    private fun hasOffset(s: String) = s.endsWith("Z") || Regex("[+-]\\d{2}:?\\d{2}$").containsMatchIn(s.trim())

    /** ISO-ish date/datetime; a string without offset is read in [zone]. */
    fun parseDateTime(raw: String, zone: TimeZone): Instant? {
        val s = raw.trim().replace(' ', 'T')
        runCatching { return Instant.parse(s) }
        runCatching { return LocalDateTime.parse(s).toInstant(zone) }
        runCatching { return LocalDate.parse(s).atTime(0, 0).toInstant(zone) }
        // 2026-12-20T10:00 with seconds missing and an offset: add seconds.
        Regex("^(\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2})([+-]\\d{2}:\\d{2}|Z)$").find(s)?.let { m ->
            runCatching { return Instant.parse(m.groupValues[1] + ":00" + m.groupValues[2]) }
        }
        return null
    }

    fun parseTimeOfDay(s: String): LocalTime? {
        val p = s.trim().split(':')
        if (p.size !in 2..3) return null
        val h = p[0].toIntOrNull() ?: return null
        val m = p[1].toIntOrNull() ?: return null
        val sec = p.getOrNull(2)?.toDoubleOrNull() ?: 0.0
        if (h !in 0..23 || m !in 0..59 || sec < 0 || sec >= 60) return null
        return LocalTime(h, m, sec.toInt(), ((sec - sec.toInt()) * 1e9).toInt())
    }

    fun round(v: Double, precision: Long, method: String): Any {
        val mult = 10.0.pow(precision.toDouble())
        val r = when (method) {
            "ceil" -> ceil(v * mult) / mult
            "floor" -> floor(v * mult) / mult
            "half" -> round(v * 2) / 2
            else -> round(v * mult) / mult
        }
        return if (precision == 0L) r.toLong() else r
    }

    // --------------------------------------------------------------------- filters

    fun filter(ev: Evaluator, name: String, v: Any?, a: List<Any?>, kw: Map<String, Any?>): Any? = when (name) {
        "float" -> toDoubleOrNull(v)?.takeIf { v !is Boolean } ?: defaultOr(arg(a, kw, 0, "default"), "float", v)
        "int" -> (if (v is Boolean) null else toLongOrNull(v)) ?: defaultOr(arg(a, kw, 0, "default"), "int", v)
        "bool" -> when {
            v is Boolean -> v
            isNumber(v) -> toDoubleOrNull(v) != 0.0
            v is String && v.trim().lowercase() in setOf("1", "true", "yes", "on", "enable") -> true
            v is String && v.trim().lowercase() in setOf("0", "false", "no", "off", "disable") -> false
            else -> defaultOr(arg(a, kw, 0, "default"), "bool", v)
        }
        "round" -> toDoubleOrNull(v)?.takeIf { v !is Boolean }?.let { d ->
            round(d, toLongOrNull(arg(a, kw, 0, "precision").takeIf(::has)) ?: 0L, pyStr(arg(a, kw, 1, "method").takeIf(::has) ?: "common"))
        } ?: defaultOr(arg(a, kw, 2, "default"), "round", v)
        "abs" -> when (v) { is Long -> kotlin.math.abs(v); is Double -> kotlin.math.abs(v); else -> toDoubleOrNull(v)?.let { kotlin.math.abs(it) } ?: throw TemplateException("abs needs a number") }
        "sqrt" -> toDoubleOrNull(v)?.let { sqrt(it) } ?: defaultOr(arg(a, kw, 0, "default"), "sqrt", v)
        "multiply" -> toDoubleOrNull(v)?.let { it * (toDoubleOrNull(a.getOrNull(0)) ?: 1.0) } ?: defaultOr(arg(a, kw, 1, "default"), "multiply", v)
        "default", "d" -> {
            val boolean = truthy(arg(a, kw, 1, "boolean").takeIf(::has))
            val d = arg(a, kw, 0, "default_value").takeIf(::has) ?: ""
            if (v == Undefined || (boolean && !truthy(v))) d else v
        }
        "string" -> pyStr(v)
        "lower" -> pyStr(v).lowercase()
        "upper" -> pyStr(v).uppercase()
        "capitalize" -> pyStr(v).lowercase().replaceFirstChar { it.uppercase() }
        "title" -> pyStr(v).split(' ').joinToString(" ") { w -> w.lowercase().replaceFirstChar { it.uppercase() } }
        "trim" -> pyStr(v).trim()
        "replace" -> replaceChecked(ev, pyStr(v), pyStr(a.getOrNull(0)), pyStr(a.getOrNull(1)))
        "length", "count" -> when (v) { is String -> v.length.toLong(); is Map<*, *> -> v.size.toLong(); else -> ev.iterate(v).size.toLong() }
        "first" -> ev.iterate(v).firstOrNull() ?: Undefined
        "last" -> ev.iterate(v).lastOrNull() ?: Undefined
        "list" -> ev.iterate(v)
        "join" -> {
            val attr = kw["attribute"]
            val parts = ev.iterate(v).map { if (attr != null) pyStr(ev.getAttr(it, pyStr(attr))) else pyStr(it) }
            joinChecked(ev, parts, a.getOrNull(0)?.let(::pyStr) ?: "")
        }
        "sum" -> ev.iterate(v).fold(toDoubleOrNull(kw["start"])?.let { s -> if (kw["start"] is Long) s.toLong() else s } ?: 0L as Any?) { acc, x ->
            Ops.binary(ev, "+", acc, kw["attribute"]?.let { ev.getAttr(x, pyStr(it)) } ?: x)
        }
        "min" -> ev.iterate(v).let { l -> if (l.isEmpty()) Undefined else l.reduce { x, y -> if (Ops.order(y, x) < 0) y else x } }
        "max" -> ev.iterate(v).let { l -> if (l.isEmpty()) Undefined else l.reduce { x, y -> if (Ops.order(y, x) > 0) y else x } }
        "sort" -> {
            val attr = kw["attribute"]?.let(::pyStr)
            val sorted = ev.iterate(v).sortedWith { x, y -> if (attr != null) Ops.order(ev.getAttr(x, attr), ev.getAttr(y, attr)) else Ops.order(x, y) }
            if (truthy(kw["reverse"] ?: a.getOrNull(0))) sorted.reversed() else sorted
        }
        "reverse" -> if (v is String) v.reversed() else ev.iterate(v).reversed()
        "unique" -> ev.iterate(v).fold(ArrayList<Any?>()) { acc, x -> if (acc.none { Ops.equal(it, x) }) acc += x; acc }
        "map" -> {
            val attr = kw["attribute"]
            val items = ev.iterate(v)
            if (attr != null) items.map { ev.getAttr(it, pyStr(attr)) }
            else { val f = pyStr(a.getOrNull(0)); items.map { filter(ev, f, it, a.drop(1), emptyMap()) } }
        }
        "select", "reject" -> {
            val keep = name == "select"
            ev.iterate(v).filter { x -> (if (a.isEmpty()) truthy(x) else test(ev, pyStr(a[0]), x, a.drop(1))) == keep }
        }
        "selectattr", "rejectattr" -> {
            val keep = name == "selectattr"
            val attr = pyStr(a.getOrNull(0))
            ev.iterate(v).filter { x ->
                val av = ev.getAttr(x, attr)
                (if (a.size < 2) truthy(av) else test(ev, pyStr(a[1]), av, a.drop(2))) == keep
            }
        }
        "items" -> when (v) { is Map<*, *> -> v.map { listOf(it.key, it.value) }; is AttributesView -> v.asMap().map { listOf(it.key, it.value) }; else -> throw TemplateException("items needs a mapping") }
        "dictsort" -> (v as? Map<*, *>)?.entries?.sortedWith { x, y -> Ops.order(x.key, y.key) }?.map { listOf(it.key, it.value) } ?: throw TemplateException("dictsort needs a mapping")
        "batch" -> { val n = toLongStrict(a.getOrNull(0)).toInt().coerceAtLeast(1); ev.iterate(v).chunked(n) }
        "slugify" -> com.homecore.smarthome.entity.slugify(pyStr(v))
        "tojson", "to_json" -> Json.encodeToString(JsonElement.serializer(), valueToJson(v))
        "from_json" -> runCatching { jsonToValue(Json.parseToJsonElement(pyStr(v))) }.getOrElse { defaultOr(arg(a, kw, 0, "default"), "from_json", v) }
        "as_timestamp" -> asTimestamp(ev, v) ?: defaultOr(arg(a, kw, 0, "default"), "as_timestamp", v)
        "as_datetime" -> asDatetime(ev, v) ?: defaultOr(arg(a, kw, 0, "default"), "as_datetime", v)
        "as_local" -> (v as? TemplateDateTime)?.let { TemplateDateTime(it.instant, ev.host.timeZone) } ?: throw TemplateException("as_local needs a datetime")
        "timestamp_local", "timestamp_utc", "timestamp_custom" -> {
            val ts = toDoubleOrNull(v)?.takeIf { v !is Boolean }
            if (ts == null) defaultOr(arg(a, kw, if (name == "timestamp_custom") 2 else 0, "default"), name, v)
            else {
                val local = name == "timestamp_local" || (name == "timestamp_custom" && (arg(a, kw, 1, "local").let { !has(it) || truthy(it) }))
                val dt = TemplateDateTime(Instant.fromEpochMilliseconds((ts * 1000).toLong()), if (local) ev.host.timeZone else TimeZone.UTC)
                if (name == "timestamp_custom") strftime(dt, pyStr(arg(a, kw, 0, "format_string").takeIf(::has) ?: "%Y-%m-%d %H:%M:%S")) else dt.isoFormat('T')
            }
        }
        "regex_match", "regex_search", "regex_findall", "regex_findall_index", "regex_replace" -> {
            val pattern = pyStr(arg(a, kw, 0, if (name == "regex_replace") "find" else "find").takeIf(::has) ?: "")
            if (pattern.length > MAX_REGEX) throw TemplateException("Regex too long")
            val ignoreCase = truthy(kw["ignorecase"] ?: if (name == "regex_replace") a.getOrNull(2) else if (name == "regex_findall_index") a.getOrNull(2) else a.getOrNull(1))
            val re = runCatching { Regex(pattern, if (ignoreCase) setOf(RegexOption.IGNORE_CASE) else emptySet()) }.getOrElse { throw TemplateException("Invalid regex '$pattern'") }
            val s = pyStr(v)
            when (name) {
                "regex_match" -> re.find(s)?.range?.first == 0
                "regex_search" -> re.containsMatchIn(s)
                "regex_findall" -> re.findAll(s).map { m -> if (m.groupValues.size > 1) m.groupValues[1] else m.value }.toList()
                "regex_findall_index" -> re.findAll(s).map { m -> if (m.groupValues.size > 1) m.groupValues[1] else m.value }.toList()
                    .getOrNull(toLongOrNull(a.getOrNull(1))?.toInt() ?: 0) ?: throw TemplateException("regex_findall_index: no match")
                else -> regexReplaceChecked(ev, re, s, pyStr(arg(a, kw, 1, "replace").takeIf(::has) ?: "").replace(Regex("\\\\(\\d)"), "\\$$1"))
            }
        }
        "contains" -> Ops.contains(v, a.getOrNull(0))
        "is_defined" -> if (v == Undefined) throw TemplateException("Value is undefined") else v
        "iif" -> when { v == null || v == Undefined -> a.getOrElse(2) { a.getOrNull(1) }; truthy(v) -> a.getOrElse(0) { true }; else -> a.getOrElse(1) { false } }
        "split" -> pyStr(v).let { s -> val sep = a.getOrNull(0)?.let(::pyStr); if (sep == null) s.trim().split(Regex("\\s+")).filter { it.isNotEmpty() } else s.split(sep) }
        "is_number" -> isNumeric(v)
        "has_value" -> ev.stateOf(pyStr(v))?.state.let { it != null && it != "unknown" && it != "unavailable" }
        "state_attr" -> ev.stateOf(pyStr(v))?.attributes?.get(pyStr(a.getOrNull(0)))?.let(::jsonToValue)
        "is_state" -> ev.stateOf(pyStr(v))?.state == pyStr(a.getOrNull(0))
        "states" -> global(ev, "states").let { (it as StatesObject).call(listOf(v) + a, kw) }
        "expand" -> (global(ev, "expand") as TemplateFunction).call(listOf(v), emptyMap())
        "log", "sin", "cos", "tan" -> toDoubleOrNull(v)?.let { d -> when (name) { "log" -> kotlin.math.ln(d) / (toDoubleOrNull(a.getOrNull(0))?.let { kotlin.math.ln(it) } ?: 1.0); "sin" -> kotlin.math.sin(d); "cos" -> kotlin.math.cos(d); else -> kotlin.math.tan(d) } }
            ?: throw TemplateException("$name needs a number")
        else -> throw TemplateException("No filter named '$name'")
    }

    // --------------------------------------------------------------------- tests

    fun test(ev: Evaluator, name: String, v: Any?, a: List<Any?>): Boolean = when (name) {
        "defined" -> v != Undefined
        "undefined" -> v == Undefined
        "none" -> v == null
        "number" -> isNumber(v)
        "integer" -> v is Long
        "float" -> v is Double
        "string" -> v is String
        "boolean" -> v is Boolean
        "true" -> v == true
        "false" -> v == false
        "mapping" -> v is Map<*, *> || v is AttributesView
        "sequence", "list", "iterable" -> v is List<*> || v is String || v is Map<*, *>
        "datetime" -> v is TemplateDateTime
        "even" -> toLongStrict(v) % 2 == 0L
        "odd" -> toLongStrict(v) % 2 != 0L
        "divisibleby" -> toLongStrict(a.getOrNull(0)).let { d -> d != 0L && toLongStrict(v) % d == 0L }
        "eq", "==", "equalto", "sameas" -> Ops.equal(v, a.getOrNull(0))
        "ne", "!=" -> !Ops.equal(v, a.getOrNull(0))
        "lt", "<", "lessthan" -> Ops.order(v, a.getOrNull(0)) < 0
        "le", "<=" -> Ops.order(v, a.getOrNull(0)) <= 0
        "gt", ">", "greaterthan" -> Ops.order(v, a.getOrNull(0)) > 0
        "ge", ">=" -> Ops.order(v, a.getOrNull(0)) >= 0
        "in" -> Ops.contains(a.getOrNull(0), v)
        "contains" -> Ops.contains(v, a.getOrNull(0))
        "match", "search" -> filter(ev, "regex_$name", v, a, emptyMap()) as Boolean
        "is_number" -> isNumeric(v)
        "has_value" -> filter(ev, "has_value", v, a, emptyMap()) as Boolean
        "is_state" -> filter(ev, "is_state", v, a, emptyMap()) as Boolean
        "lower" -> v is String && v == v.lowercase()
        "upper" -> v is String && v == v.uppercase()
        else -> throw TemplateException("No test named '$name'")
    }

    // --------------------------------------------------------------------- methods on plain values

    fun stringMethod(ev: Evaluator, s: String, name: String): TemplateFunction? = when (name) {
        "lower" -> fn { _, _ -> s.lowercase() }
        "upper" -> fn { _, _ -> s.uppercase() }
        "strip" -> fn { a, _ -> a.getOrNull(0)?.let { c -> s.trim { it in pyStr(c) } } ?: s.trim() }
        "lstrip" -> fn { _, _ -> s.trimStart() }
        "rstrip" -> fn { _, _ -> s.trimEnd() }
        "title" -> fn { _, kw -> filter(ev, "title", s, emptyList(), kw) }
        "capitalize" -> fn { _, kw -> filter(ev, "capitalize", s, emptyList(), kw) }
        "split" -> fn { a, _ -> filter(ev, "split", s, a, emptyMap()) }
        "startswith" -> fn { a, _ -> s.startsWith(pyStr(a.getOrNull(0))) }
        "endswith" -> fn { a, _ -> s.endsWith(pyStr(a.getOrNull(0))) }
        "replace" -> fn { a, _ -> replaceChecked(ev, s, pyStr(a.getOrNull(0)), pyStr(a.getOrNull(1))) }
        "find" -> fn { a, _ -> s.indexOf(pyStr(a.getOrNull(0))).toLong() }
        "count" -> fn { a, _ -> countOccurrences(ev, s, pyStr(a.getOrNull(0))) }
        "isdigit" -> fn { _, _ -> s.isNotEmpty() && s.all { it.isDigit() } }
        "join" -> fn { a, _ -> joinChecked(ev, ev.iterate(a.getOrNull(0)).map { pyStr(it) }, s) }
        "zfill" -> fn { a, _ -> s.padStart(toLongStrict(a.getOrNull(0)).toInt().coerceAtMost(ev.limits.maxOutput), '0') }
        else -> null
    }

    fun listMethod(l: List<*>, name: String): TemplateFunction? = when (name) {
        "index" -> fn { a, _ -> l.indexOfFirst { Ops.equal(it, a.getOrNull(0)) }.toLong().also { if (it < 0) throw TemplateException("Value not in list") } }
        "count" -> fn { a, _ -> l.count { Ops.equal(it, a.getOrNull(0)) }.toLong() }
        else -> null
    }

    fun mapMethod(m: Map<*, *>, name: String): TemplateFunction? = when (name) {
        "get" -> fn { a, _ -> val k = pyStr(a.getOrNull(0)); if (m.containsKey(k)) m[k] else a.getOrNull(1) }
        "items" -> fn { _, _ -> m.map { listOf(it.key, it.value) } }
        "keys" -> fn { _, _ -> m.keys.toList() }
        "values" -> fn { _, _ -> m.values.toList() }
        else -> null
    }

    @Suppress("unused")
    private fun localNow(ev: Evaluator) = ev.host.now().toLocalDateTime(ev.host.timeZone)
}
