package com.homecore.smarthome.automation

import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.Instant
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atTime
import kotlinx.datetime.plus
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlin.math.PI
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.tan
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

/** Time-of-day, duration and weekday parsing shared by triggers, conditions and helpers. */
object TimeSpec {
    val WEEKDAYS = listOf("mon", "tue", "wed", "thu", "fri", "sat", "sun")

    /** `HH:MM` or `HH:MM:SS`. */
    fun parseTime(s: String): LocalTime? {
        val p = s.trim().split(':')
        if (p.size !in 2..3) return null
        val h = p[0].toIntOrNull() ?: return null
        val m = p[1].toIntOrNull() ?: return null
        val sec = p.getOrNull(2)?.toDoubleOrNull() ?: 0.0
        if (h !in 0..23 || m !in 0..59 || sec < 0 || sec >= 60) return null
        return LocalTime(h, m, sec.toInt())
    }

    /**
     * HA durations: seconds (number), `HH:MM`, `HH:MM:SS(.fff)`, `D days, HH:MM:SS`, or
     * `{days, hours, minutes, seconds, milliseconds}`. Negative values are allowed (sun offsets).
     */
    fun parseDuration(e: JsonElement?): Duration? = when (e) {
        null, JsonNull -> null
        is JsonPrimitive -> if (e.isString) parseDurationString(e.content) else e.doubleOrNull?.let { (it * 1000).toLong().milliseconds }
        is JsonObject -> {
            fun n(k: String) = (e[k] as? JsonPrimitive)?.let { it.doubleOrNull ?: it.content.toDoubleOrNull() } ?: 0.0
            if (e.keys.any { it !in setOf("days", "hours", "minutes", "seconds", "milliseconds") }) null
            else (n("days") * 86_400_000 + n("hours") * 3_600_000 + n("minutes") * 60_000 + n("seconds") * 1000 + n("milliseconds")).toLong().milliseconds
        }
        else -> null
    }

    fun parseDurationString(raw: String): Duration? {
        var s = raw.trim()
        if (s.isEmpty()) return null
        s.toDoubleOrNull()?.let { return (it * 1000).toLong().milliseconds }
        var negative = false
        if (s.startsWith("-")) { negative = true; s = s.drop(1) } else if (s.startsWith("+")) s = s.drop(1)
        var days = 0L
        Regex("^(\\d+) days?, (.*)$").find(s)?.let { days = it.groupValues[1].toLong(); s = it.groupValues[2] }
        val p = s.split(':')
        if (p.size !in 2..3) return null
        val h = p[0].toLongOrNull() ?: return null
        val m = p[1].toLongOrNull() ?: return null
        val sec = p.getOrNull(2)?.toDoubleOrNull() ?: 0.0
        val d = days.days + h.hours + m.minutes + (sec * 1000).toLong().milliseconds
        return if (negative) -d else d
    }

    fun weekdayIndex(day: String): Int = WEEKDAYS.indexOf(day)
}

/** NOAA sunrise/sunset (the "General Solar Position" approximation, about one minute accurate). */
object SunCalc {
    private const val ZENITH = 90.833

    /** Sunrise or sunset on [date] (local date in [zone]), or null when the sun does not rise/set that day. */
    fun event(date: LocalDate, latitude: Double, longitude: Double, zone: TimeZone, sunrise: Boolean): Instant? {
        val noonUtc = date.atTime(12, 0).toInstant(TimeZone.UTC)
        // Use the local date's UTC noon as reference; correct by longitude.
        val dayOfYear = date.dayOfYear
        val gamma = 2 * PI / 365.0 * (dayOfYear - 1)
        val eqTime = 229.18 * (0.000075 + 0.001868 * cos(gamma) - 0.032077 * sin(gamma) - 0.014615 * cos(2 * gamma) - 0.040849 * sin(2 * gamma))
        val decl = 0.006918 - 0.399912 * cos(gamma) + 0.070257 * sin(gamma) - 0.006758 * cos(2 * gamma) +
            0.000907 * sin(2 * gamma) - 0.002697 * cos(3 * gamma) + 0.00148 * sin(3 * gamma)
        val latRad = latitude * PI / 180
        val cosHa = cos(ZENITH * PI / 180) / (cos(latRad) * cos(decl)) - tan(latRad) * tan(decl)
        if (cosHa < -1 || cosHa > 1) return null
        val ha = acos(cosHa) * 180 / PI
        val minutesUtc = 720 - 4 * (longitude + (if (sunrise) ha else -ha)) - eqTime
        // Minutes after UTC midnight of the (local) date; negative / >1440 values land on the neighbouring UTC day, as they should.
        return noonUtc - 12.hours + (minutesUtc * 60_000).toLong().milliseconds
    }

    /** Next sunrise/sunset (+ [offset]) strictly after [after]. */
    fun next(after: Instant, latitude: Double, longitude: Double, zone: TimeZone, sunrise: Boolean, offset: Duration = Duration.ZERO): Instant? {
        val today = after.toLocalDateTime(zone).date
        for (d in -1..366) {
            val date = today.plus(d, DateTimeUnit.DAY)
            val e = event(date, latitude, longitude, zone, sunrise)?.plus(offset) ?: continue
            if (e > after) return e
        }
        return null
    }

    /** Solar elevation in degrees at [at]. */
    fun elevation(at: Instant, latitude: Double, longitude: Double): Double {
        val utc = at.toLocalDateTime(TimeZone.UTC)
        val gamma = 2 * PI / 365.0 * (utc.dayOfYear - 1 + (utc.hour - 12) / 24.0)
        val eqTime = 229.18 * (0.000075 + 0.001868 * cos(gamma) - 0.032077 * sin(gamma) - 0.014615 * cos(2 * gamma) - 0.040849 * sin(2 * gamma))
        val decl = 0.006918 - 0.399912 * cos(gamma) + 0.070257 * sin(gamma) - 0.006758 * cos(2 * gamma) +
            0.000907 * sin(2 * gamma) - 0.002697 * cos(3 * gamma) + 0.00148 * sin(3 * gamma)
        val minutes = utc.hour * 60 + utc.minute + utc.second / 60.0
        val tst = minutes + eqTime + 4 * longitude
        val ha = (tst / 4 - 180) * PI / 180
        val lat = latitude * PI / 180
        val cosZen = sin(lat) * sin(decl) + cos(lat) * cos(decl) * cos(ha)
        return 90 - acos(cosZen.coerceIn(-1.0, 1.0)) * 180 / PI
    }
}

/** Local helpers. */
internal fun Instant.local(zone: TimeZone): LocalDateTime = toLocalDateTime(zone)

internal fun nextLocalTime(after: Instant, time: LocalTime, zone: TimeZone, weekdays: Set<Int>? = null): Instant {
    val today = after.toLocalDateTime(zone).date
    for (d in 0..8) {
        val date = today.plus(d, DateTimeUnit.DAY)
        if (weekdays != null && date.dayOfWeek.ordinal !in weekdays) continue
        val at = date.atTime(time).toInstant(zone)
        if (at > after) return at
    }
    return after + 1.days
}
