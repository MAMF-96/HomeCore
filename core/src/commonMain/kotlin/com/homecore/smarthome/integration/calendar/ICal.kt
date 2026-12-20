package com.homecore.smarthome.integration.calendar

import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.Instant
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atStartOfDayIn
import kotlinx.datetime.atTime
import kotlinx.datetime.daysUntil
import kotlinx.datetime.isoDayNumber
import kotlinx.datetime.plus
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime

class ICalException(message: String) : Exception(message)

/** DTSTART / DTEND / EXDATE value: a date, or a local date-time in [zone] (UTC for `...Z`). */
sealed interface ICalTime {
    data class Date(val date: LocalDate) : ICalTime
    data class DateTime(val local: LocalDateTime, val zone: TimeZone) : ICalTime
}

/** A parsed `VEVENT` before recurrence expansion. */
class RawEvent(
    val uid: String, val summary: String, val description: String?, val location: String?, val status: String?,
    val start: ICalTime, val end: ICalTime?, val durationSeconds: Long?, val rrule: RRule?,
    val exdates: List<ICalTime>, val rdates: List<ICalTime>, val recurrenceId: ICalTime?, val transparent: Boolean,
)

class RRule(
    val freq: String, val interval: Int, val count: Int?, val until: ICalTime?,
    val byDay: List<Pair<Int, DayOfWeek>>, val byMonthDay: List<Int>, val byMonth: List<Int>, val wkst: DayOfWeek,
)

/** One concrete occurrence of an event. All-day events have [allDay]; [start] / [end] are then midnight in the display zone. */
data class CalEvent(
    val uid: String, val summary: String, val description: String?, val location: String?,
    val allDay: Boolean, val start: Instant, val end: Instant,
    val startDate: LocalDate? = null, val endDate: LocalDate? = null,
    val recurring: Boolean = false,
)

/**
 * iCalendar (RFC 5545) reader for calendar feeds and CalDAV. Reads VEVENTs with DTSTART (date, UTC, floating, `TZID=`), DTEND /
 * DURATION, SUMMARY / DESCRIPTION / LOCATION, STATUS, EXDATE / RDATE, RECURRENCE-ID overrides and RRULE
 * (FREQ DAILY / WEEKLY / MONTHLY / YEARLY with INTERVAL, COUNT, UNTIL, BYDAY (nth), BYMONTHDAY, BYMONTH).
 * Bounded: input size, events, and occurrences per expansion.
 */
object ICal {
    const val MAX_BYTES = 5_000_000
    const val MAX_EVENTS = 5_000
    const val MAX_OCCURRENCES = 5_000
    /** Candidate periods (days / weeks / months / years) one [expand] call may walk across ALL events together. */
    const val MAX_PERIODS = 200_000
    const val MAX_LINE = 65_536
    const val MAX_EXDATES = 1_000
    const val MAX_RDATES = 1_000

    // ------------------------------------------------------------------ reading

    private class Prop(val name: String, val params: Map<String, String>, val value: String)

    /** Joins folded lines (RFC 5545 3.1) into logical lines; one builder per logical line, each capped at [MAX_LINE] chars. */
    internal fun unfold(text: String): List<String> {
        val out = ArrayList<String>()
        var cur: StringBuilder? = null
        var start = 0
        val n = text.length
        while (start <= n) {
            var end = text.indexOf('\n', start).let { if (it < 0) n else it }
            val next = end + 1
            if (end > start && text[end - 1] == '\r') end--
            if (end > start) {
                val first = text[start]
                if ((first == ' ' || first == '\t') && cur != null) {
                    val room = MAX_LINE - cur.length
                    if (room > 0) cur.append(text, start + 1, minOf(end, start + 1 + room))
                } else {
                    cur?.let { out += it.toString() }
                    cur = StringBuilder().also { it.append(text, start, minOf(end, start + MAX_LINE)) }
                }
            }
            start = next
        }
        cur?.let { out += it.toString() }
        return out
    }

    private fun parseProp(line: String): Prop? {
        var i = 0
        var inQuote = false
        while (i < line.length) {
            val c = line[i]
            if (c == '"') inQuote = !inQuote
            if (c == ':' && !inQuote) break
            i++
        }
        if (i >= line.length) return null
        val head = line.substring(0, i)
        val value = line.substring(i + 1)
        val parts = splitUnquoted(head, ';')
        val params = parts.drop(1).mapNotNull { p -> p.indexOf('=').takeIf { it > 0 }?.let { p.substring(0, it).uppercase() to p.substring(it + 1).trim('"') } }.toMap()
        return Prop(parts[0].uppercase(), params, value)
    }

    private fun splitUnquoted(s: String, sep: Char): List<String> {
        val out = ArrayList<String>(); var start = 0; var q = false
        for ((i, c) in s.withIndex()) { if (c == '"') q = !q else if (c == sep && !q) { out += s.substring(start, i); start = i + 1 } }
        out += s.substring(start)
        return out
    }

    fun unescape(s: String): String {
        if ('\\' !in s) return s
        val sb = StringBuilder()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) {
                when (val n = s[i + 1]) { 'n', 'N' -> sb.append('\n'); else -> sb.append(n) }
                i += 2
            } else { sb.append(c); i++ }
        }
        return sb.toString()
    }

    fun escape(s: String): String = s.replace("\\", "\\\\").replace(";", "\\;").replace(",", "\\,").replace("\r\n", "\\n").replace("\n", "\\n")

    /** Parses all VEVENTs of [text]. [defaultZone] is used for floating times and unknown `TZID`s. */
    fun parse(text: String, defaultZone: TimeZone = TimeZone.UTC): List<RawEvent> {
        if (text.length > MAX_BYTES) throw ICalException("The calendar is larger than $MAX_BYTES bytes")
        val events = ArrayList<RawEvent>()
        var props: MutableList<Prop>? = null
        var depth = 0
        for (line in unfold(text)) {
            val p = parseProp(line) ?: continue
            when {
                p.name == "BEGIN" && p.value.equals("VEVENT", true) -> { props = mutableListOf(); depth = 0 }
                p.name == "BEGIN" && props != null -> depth++        // VALARM and friends
                p.name == "END" && p.value.equals("VEVENT", true) && props != null && depth == 0 -> {
                    buildEvent(props, defaultZone)?.let { events += it }
                    props = null
                    if (events.size >= MAX_EVENTS) return events
                }
                p.name == "END" && props != null -> depth--
                props != null && depth == 0 -> props += p
            }
        }
        return events
    }

    private fun buildEvent(props: List<Prop>, zone: TimeZone): RawEvent? {
        fun first(n: String) = props.firstOrNull { it.name == n }
        val startProp = first("DTSTART") ?: return null
        val start = parseTime(startProp, zone) ?: return null
        val end = first("DTEND")?.let { parseTime(it, zone) } ?: first("DUE")?.let { parseTime(it, zone) }
        val rrule = try { first("RRULE")?.value?.let { parseRRule(it, zone) } } catch (e: InvalidRule) { return null }
        return RawEvent(
            uid = first("UID")?.value ?: "event-${props.hashCode()}",
            summary = first("SUMMARY")?.value?.let(::unescape).orEmpty(),
            description = first("DESCRIPTION")?.value?.let(::unescape)?.ifBlank { null },
            location = first("LOCATION")?.value?.let(::unescape)?.ifBlank { null },
            status = first("STATUS")?.value?.uppercase(),
            start = start, end = end, durationSeconds = first("DURATION")?.value?.let(::parseDuration),
            rrule = rrule,
            exdates = timeList(props, "EXDATE", zone, MAX_EXDATES),
            rdates = timeList(props, "RDATE", zone, MAX_RDATES),
            recurrenceId = first("RECURRENCE-ID")?.let { parseTime(it, zone) },
            transparent = first("TRANSP")?.value.equals("TRANSPARENT", true),
        )
    }

    /** EXDATE / RDATE values of all [name] properties, at most [max] of them (a hostile feed cannot make this large). */
    private fun timeList(props: List<Prop>, name: String, zone: TimeZone, max: Int): List<ICalTime> {
        val out = ArrayList<ICalTime>()
        for (p in props) {
            if (p.name != name) continue
            for (part in p.value.split(',')) {
                if (out.size >= max) return out
                parseTime(Prop(p.name, p.params, part.trim()), zone)?.let { out += it }
            }
        }
        return out
    }

    private fun parseTime(p: Prop, defaultZone: TimeZone): ICalTime? {
        val v = p.value.trim()
        try {
            if (p.params["VALUE"] == "DATE" || (v.length == 8 && v.all { it.isDigit() })) return ICalTime.Date(date(v.take(8)))
            if (v.length < 15 || v[8] != 'T') return null
            val local = LocalDateTime(date(v.take(8)), LocalTime(v.substring(9, 11).toInt(), v.substring(11, 13).toInt(), v.substring(13, 15).toInt()))
            val zone = when {
                v.endsWith("Z") -> TimeZone.UTC
                p.params["TZID"] != null -> runCatching { TimeZone.of(p.params["TZID"]!!) }.getOrDefault(defaultZone)
                else -> defaultZone
            }
            return ICalTime.DateTime(local, zone)
        } catch (e: IllegalArgumentException) {
            return null
        }
    }

    private fun date(s: String) = LocalDate(s.substring(0, 4).toInt(), s.substring(4, 6).toInt(), s.substring(6, 8).toInt())

    /** `PT1H30M`, `P1D`, `-PT15M`, `P1W` → seconds. */
    fun parseDuration(s: String): Long? {
        var i = 0
        var neg = false
        if (s.startsWith("-")) { neg = true; i++ } else if (s.startsWith("+")) i++
        if (i >= s.length || s[i] != 'P') return null
        i++
        var total = 0L; var num = 0L; var inTime = false; var any = false
        while (i < s.length) {
            val c = s[i++]
            when {
                c.isDigit() -> num = num * 10 + (c - '0')
                c == 'T' -> inTime = true
                else -> {
                    total += num * when (c) { 'W' -> 604_800; 'D' -> 86_400; 'H' -> 3_600; 'M' -> if (inTime) 60 else return null; 'S' -> 1; else -> return null }
                    num = 0; any = true
                }
            }
        }
        return if (any) (if (neg) -total else total) else null
    }

    private val DAYS = mapOf("MO" to DayOfWeek.MONDAY, "TU" to DayOfWeek.TUESDAY, "WE" to DayOfWeek.WEDNESDAY, "TH" to DayOfWeek.THURSDAY, "FR" to DayOfWeek.FRIDAY, "SA" to DayOfWeek.SATURDAY, "SU" to DayOfWeek.SUNDAY)

    /** A rule whose BYxxx values are out of range: the whole event is skipped. */
    private class InvalidRule : Exception()

    private fun intList(v: String?, valid: (Int) -> Boolean): List<Int> =
        v?.split(',')?.map { it.trim().toIntOrNull()?.takeIf(valid) ?: throw InvalidRule() }.orEmpty()

    private fun parseRRule(v: String, zone: TimeZone): RRule? {
        val m = v.split(';').mapNotNull { kv -> kv.indexOf('=').takeIf { it > 0 }?.let { kv.substring(0, it).uppercase() to kv.substring(it + 1) } }.toMap()
        val freq = m["FREQ"]?.uppercase()?.takeIf { it in setOf("DAILY", "WEEKLY", "MONTHLY", "YEARLY") } ?: return null
        val byDay = m["BYDAY"]?.split(',')?.map { d0 ->
            val d = d0.trim()
            val wd = DAYS[d.takeLast(2).uppercase()] ?: throw InvalidRule()
            val n = d.dropLast(2).ifBlank { "0" }.toIntOrNull() ?: throw InvalidRule()
            if (n != 0 && n !in -53..53) throw InvalidRule()
            n to wd
        }.orEmpty()
        return RRule(
            freq = freq, interval = (m["INTERVAL"]?.toIntOrNull() ?: 1).coerceIn(1, 1000), count = m["COUNT"]?.toIntOrNull()?.takeIf { it > 0 },
            until = m["UNTIL"]?.let { parseTime(Prop("UNTIL", emptyMap(), it), zone) },
            byDay = byDay, byMonthDay = intList(m["BYMONTHDAY"]) { it != 0 && it in -31..31 },
            byMonth = intList(m["BYMONTH"]) { it in 1..12 }, wkst = DAYS[m["WKST"]?.uppercase()] ?: DayOfWeek.MONDAY,
        )
    }

    // ------------------------------------------------------------------ expansion

    private fun ICalTime.instant(): Instant = when (this) {
        is ICalTime.Date -> date.atStartOfDayIn(TimeZone.UTC)
        is ICalTime.DateTime -> local.toInstant(zone)
    }

    /**
     * Occurrences of [events] that overlap `[from, to)`, sorted by start. Times are shown in [display] (all-day events
     * start at midnight of their date there). At most [MAX_OCCURRENCES] are returned.
     */
    fun expand(events: List<RawEvent>, from: Instant, to: Instant, display: TimeZone): List<CalEvent> {
        val overrides = events.filter { it.recurrenceId != null }.groupBy { it.uid }
        val out = ArrayList<CalEvent>()
        val budget = Budget(MAX_PERIODS)
        for (e in events) {
            if (e.recurrenceId != null) continue
            if (e.status == "CANCELLED") continue
            val own = overrides[e.uid].orEmpty()
            val overridden = own.mapNotNull { it.recurrenceId?.instant() }.toSet()
            val ex = ExcludedTimes(e.exdates)
            val recurring = e.rrule != null || e.rdates.isNotEmpty()
            val starts = if (!recurring) listOf(e.start) else occurrenceStarts(e, from, to, budget)
            for (s in starts) {
                val si = s.instant()
                if (si in overridden) continue
                if (ex.contains(s)) continue
                toEvent(e, s, display, recurring = recurring)?.let { if (it.end > from && it.start < to) out += it }
                if (out.size >= MAX_OCCURRENCES) return out.sortedBy { it.start }
            }
        }
        // Overrides replace one occurrence each.
        for (e in events) {
            if (e.recurrenceId == null || e.status == "CANCELLED") continue
            toEvent(e, e.start, display, recurring = true)?.let { if (it.end > from && it.start < to) out += it }
        }
        return out.sortedBy { it.start }.take(MAX_OCCURRENCES)
    }

    /** Iteration budget shared by every event of one [expand] call. */
    internal class Budget(var left: Int) {
        fun take(): Boolean { if (left <= 0) return false; left--; return true }
    }

    /** EXDATE values as hash sets (O(1) per occurrence instead of a scan of the whole list). */
    private class ExcludedTimes(list: List<ICalTime>) {
        private val instants = HashSet<Instant>()
        private val dateOnly = HashSet<LocalDate>()
        private val localDates = HashSet<LocalDate>()
        init {
            for (t in list) { instants += t.instant(); when (t) { is ICalTime.Date -> dateOnly += t.date; is ICalTime.DateTime -> localDates += t.local.date } }
        }
        fun contains(s: ICalTime): Boolean = s.instant() in instants || when (s) {
            is ICalTime.Date -> s.date in dateOnly || s.date in localDates
            is ICalTime.DateTime -> s.local.date in dateOnly
        }
    }

    private fun toEvent(e: RawEvent, start: ICalTime, display: TimeZone, recurring: Boolean): CalEvent? {
        val summary = e.summary
        when (start) {
            is ICalTime.Date -> {
                val days = when (val en = e.end) {
                    is ICalTime.Date -> e.start.let { s -> (s as? ICalTime.Date)?.date?.daysUntil(en.date) ?: 1 }.coerceAtLeast(1)
                    else -> ((e.durationSeconds ?: 86_400L) / 86_400L).toInt().coerceAtLeast(1)
                }
                val endDate = start.date.plus(days, DateTimeUnit.DAY)
                return CalEvent(e.uid, summary, e.description, e.location, true, start.date.atStartOfDayIn(display), endDate.atStartOfDayIn(display), start.date, endDate, recurring)
            }
            is ICalTime.DateTime -> {
                val s = start.local.toInstant(start.zone)
                val dur: Long = when {
                    e.end != null -> (e.end.instant() - e.start.instant()).inWholeSeconds
                    e.durationSeconds != null -> e.durationSeconds
                    else -> 0
                }.coerceAtLeast(0)
                return CalEvent(e.uid, summary, e.description, e.location, false, s, Instant.fromEpochSeconds(s.epochSeconds + dur), recurring = recurring)
            }
        }
    }

    private fun durationSeconds(e: RawEvent): Long = when {
        e.end != null -> (e.end.instant() - e.start.instant()).inWholeSeconds
        e.durationSeconds != null -> e.durationSeconds
        e.start is ICalTime.Date -> 86_400L
        else -> 0L
    }.coerceIn(0L, 366L * 86_400L)

    /** Start times of a recurring event that may overlap `[from, to)`: only starts at or after `from - duration` are produced. */
    private fun occurrenceStarts(e: RawEvent, from: Instant, to: Instant, budget: Budget): List<ICalTime> {
        val out = ArrayList<ICalTime>()
        val first = e.start
        val rule = e.rrule
        // One day of slack: all-day starts are midnight UTC, the window is in the display zone.
        val threshold = Instant.fromEpochSeconds(from.epochSeconds - durationSeconds(e) - 86_400L)
        if (rule == null) { out += first } else {
            val (zone, time) = when (first) { is ICalTime.DateTime -> first.zone to first.local.time; is ICalTime.Date -> TimeZone.UTC to LocalTime(0, 0) }
            val startDate = when (first) { is ICalTime.DateTime -> first.local.date; is ICalTime.Date -> first.date }
            val untilInstant = rule.until?.instant()
            var produced = 0
            fun emit(d: LocalDate): Boolean {          // false = stop
                val t: ICalTime = if (first is ICalTime.Date) ICalTime.Date(d) else ICalTime.DateTime(d.atTime(time), zone)
                val ti = t.instant()
                if (ti < first.instant() && d < startDate) return true
                if (untilInstant != null && ti > untilInstant) return false
                if (rule.count != null && produced >= rule.count) return false
                produced++
                if (ti >= threshold && out.size < MAX_OCCURRENCES) out += t
                return ti <= to
            }
            // Without COUNT the series can be entered near the window; with COUNT every occurrence has to be counted from the start.
            val skipTo = if (rule.count == null) threshold.toLocalDateTime(zone).date else null
            generateDates(rule, startDate, to, zone, skipTo, budget, ::emit)
        }
        for (r in e.rdates) if (r.instant() >= threshold) out += r
        return out
    }

    /** Candidate dates in order for [rule], starting at [start] (or, with [skipTo], at the last period at or before it); [emit] returns false to stop. */
    private fun generateDates(rule: RRule, start: LocalDate, to: Instant, zone: TimeZone, skipTo: LocalDate?, budget: Budget, emit: (LocalDate) -> Boolean) {
        val limit = to.toLocalDateTime(zone).date.plus(2, DateTimeUnit.DAY)
        fun monthOk(d: LocalDate) = rule.byMonth.isEmpty() || d.monthNumber in rule.byMonth
        // Whole periods (of [rule].interval) between the series start and the entry point, minus one for safety.
        fun skipped(units: Int): Int = if (skipTo == null || units <= 0) 0 else ((units / rule.interval) - 1).coerceAtLeast(0)
        when (rule.freq) {
            "DAILY" -> {
                var d = start.plus(skipped(if (skipTo != null && skipTo > start) start.daysUntil(skipTo) else 0) * rule.interval, DateTimeUnit.DAY)
                while (d <= limit && budget.take()) {
                    if (monthOk(d) && (rule.byDay.isEmpty() || rule.byDay.any { it.second == d.dayOfWeek }) && (rule.byMonthDay.isEmpty() || matchesMonthDay(d, rule.byMonthDay))) if (!emit(d)) return
                    d = d.plus(rule.interval, DateTimeUnit.DAY)
                }
            }
            "WEEKLY" -> {
                val days = if (rule.byDay.isEmpty()) listOf(start.dayOfWeek) else rule.byDay.map { it.second }
                // Start of the week (per WKST) that holds the first occurrence.
                val back = (start.dayOfWeek.isoDayNumber - rule.wkst.isoDayNumber + 7) % 7
                var weekStart = start.plus(-back, DateTimeUnit.DAY)
                weekStart = weekStart.plus(skipped(if (skipTo != null && skipTo > weekStart) weekStart.daysUntil(skipTo) / 7 else 0) * rule.interval * 7, DateTimeUnit.DAY)
                while (weekStart <= limit && budget.take()) {
                    val inWeek = (0..6).map { weekStart.plus(it, DateTimeUnit.DAY) }.filter { it.dayOfWeek in days && it >= start && monthOk(it) }
                    for (d in inWeek) if (!emit(d)) return
                    weekStart = weekStart.plus(rule.interval * 7, DateTimeUnit.DAY)
                }
            }
            "MONTHLY" -> {
                var y = start.year; var m = start.monthNumber
                val skip = skipped(if (skipTo != null && skipTo > start) (skipTo.year - y) * 12 + (skipTo.monthNumber - m) else 0) * rule.interval
                val total = y * 12 + (m - 1) + skip
                y = total / 12; m = total % 12 + 1
                while (budget.take()) {
                    val first = LocalDate(y, m, 1)
                    if (first > limit) return
                    val days = monthDays(y, m, rule, start).filter { it >= start && monthOk(it) }.sorted()
                    for (d in days) if (!emit(d)) return
                    m += rule.interval; while (m > 12) { m -= 12; y++ }
                }
            }
            "YEARLY" -> {
                var y = start.year + skipped(if (skipTo != null && skipTo > start) skipTo.year - start.year else 0) * rule.interval
                while (budget.take()) {
                    if (LocalDate(y, 1, 1) > limit) return
                    val months = if (rule.byMonth.isEmpty()) listOf(start.monthNumber) else rule.byMonth
                    val dates = months.flatMap { m -> if (rule.byDay.isEmpty() && rule.byMonthDay.isEmpty()) listOfNotNull(runCatching { LocalDate(y, m, start.dayOfMonth) }.getOrNull()) else monthDays(y, m, rule, start) }
                        .filter { it >= start }.sorted()
                    for (d in dates) if (!emit(d)) return
                    y += rule.interval
                }
            }
        }
    }

    private fun matchesMonthDay(d: LocalDate, list: List<Int>): Boolean {
        val len = daysInMonth(d.year, d.monthNumber)
        return list.any { it == d.dayOfMonth || (it < 0 && len + it + 1 == d.dayOfMonth) }
    }

    private fun daysInMonth(y: Int, m: Int): Int = LocalDate(y, m, 1).let { it.daysUntil(it.plus(1, DateTimeUnit.MONTH)) }

    private fun monthDays(y: Int, m: Int, rule: RRule, start: LocalDate): List<LocalDate> {
        val len = daysInMonth(y, m)
        val result = LinkedHashSet<LocalDate>()
        if (rule.byDay.isNotEmpty()) {
            val all = (1..len).map { LocalDate(y, m, it) }
            for ((n, wd) in rule.byDay) {
                val same = all.filter { it.dayOfWeek == wd }
                if (n == 0) result += same.filter { rule.byMonthDay.isEmpty() || matchesMonthDay(it, rule.byMonthDay) }
                else same.getOrNull(if (n > 0) n - 1 else same.size + n)?.let { if (rule.byMonthDay.isEmpty() || matchesMonthDay(it, rule.byMonthDay)) result += it }
            }
        } else if (rule.byMonthDay.isNotEmpty()) {
            for (md in rule.byMonthDay) { val day = if (md > 0) md else len + md + 1; if (day in 1..len) result += LocalDate(y, m, day) }
        } else if (start.dayOfMonth <= len) result += LocalDate(y, m, start.dayOfMonth)
        return result.toList()
    }

    // ------------------------------------------------------------------ writing

    /** A VCALENDAR with one VEVENT for CalDAV `PUT`. All-day when [startDate] is given. */
    fun buildEvent(
        uid: String, summary: String, description: String?, location: String?,
        start: Instant?, end: Instant?, startDate: LocalDate?, endDate: LocalDate?, now: Instant,
    ): String = buildString {
        append("BEGIN:VCALENDAR\r\nVERSION:2.0\r\nPRODID:-//HomeCore//Calendar//EN\r\nBEGIN:VEVENT\r\n")
        append("UID:").append(escapeUid(uid)).append("\r\n")
        append("DTSTAMP:").append(utc(now)).append("\r\n")
        if (startDate != null) {
            append("DTSTART;VALUE=DATE:").append(dateStr(startDate)).append("\r\n")
            append("DTEND;VALUE=DATE:").append(dateStr(endDate ?: startDate.plus(1, DateTimeUnit.DAY))).append("\r\n")
        } else {
            append("DTSTART:").append(utc(start ?: now)).append("\r\n")
            append("DTEND:").append(utc(end ?: Instant.fromEpochSeconds((start ?: now).epochSeconds + 3600))).append("\r\n")
        }
        append("SUMMARY:").append(escape(summary)).append("\r\n")
        description?.takeIf { it.isNotBlank() }?.let { append("DESCRIPTION:").append(escape(it)).append("\r\n") }
        location?.takeIf { it.isNotBlank() }?.let { append("LOCATION:").append(escape(it)).append("\r\n") }
        append("END:VEVENT\r\nEND:VCALENDAR\r\n")
    }

    private fun escapeUid(u: String) = u.filter { it.isLetterOrDigit() || it == '-' || it == '_' || it == '@' || it == '.' }

    private fun dateStr(d: LocalDate) = "${d.year.toString().padStart(4, '0')}${d.monthNumber.toString().padStart(2, '0')}${d.dayOfMonth.toString().padStart(2, '0')}"

    /** `20250301T120000Z`. */
    fun utc(i: Instant): String {
        val l = i.toLocalDateTime(TimeZone.UTC)
        return dateStr(l.date) + "T" + l.hour.toString().padStart(2, '0') + l.minute.toString().padStart(2, '0') + l.second.toString().padStart(2, '0') + "Z"
    }
}
