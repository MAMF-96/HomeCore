package com.homecore.smarthome.integration.calendar

import com.homecore.smarthome.debug.DebugLogger
import com.homecore.smarthome.entity.EntityServiceHandler
import com.homecore.smarthome.entity.LegacyKeys
import com.homecore.smarthome.entity.ServiceCall
import com.homecore.smarthome.entity.States
import com.homecore.smarthome.integration.entity.DeviceSpec
import com.homecore.smarthome.integration.entity.EntityIntegration
import com.homecore.smarthome.integration.entity.EntitySpec
import com.homecore.smarthome.integration.net.NetHttp
import com.homecore.smarthome.model.IntegrationConfig
import com.homecore.smarthome.model.IntegrationHealth
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.isActive
import kotlinx.datetime.Clock
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.Instant
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.plus
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * A calendar as `calendar.<name>`: `on` while an event is running (attributes of that event, else of the next one), `off`
 * otherwise. Source: a CalDAV collection (`options["mode"]=caldav`; Basic / Digest auth; events can be created) or a read-only
 * iCal URL (`mode=ical`, default). `options["url"]` holds the address (it may carry a secret token: it is never logged).
 * Services: `calendar.get_events` (with response) and `calendar.create_event` (CalDAV only).
 */
class CalendarIntegration(
    config: IntegrationConfig,
    logger: DebugLogger,
    private val http: NetHttp,
    private val zone: () -> TimeZone = { TimeZone.currentSystemDefault() },
    private val clock: Clock = Clock.System,
) : EntityIntegration(config, logger) {

    private val mode get() = (config.options["mode"] ?: if (config.options["url"]?.contains("/dav", true) == true) "caldav" else "ical").lowercase()
    private val url: String get() = config.options["url"]?.trim().orEmpty().let { if (it.startsWith("webcal://")) "https://" + it.removePrefix("webcal://") else it }
    private val refreshMs = ((config.options["interval_min"]?.toLongOrNull() ?: 15).coerceIn(1, 1440)) * 60_000L

    private var dav: CalDavClient? = null
    private var calendarUrl: String? = null
    private var raw: List<RawEvent> = emptyList()
    private var fetchedFrom: Instant = Instant.DISTANT_FUTURE
    private var fetchedTo: Instant = Instant.DISTANT_PAST
    private val refreshNow = MutableStateFlow(0)

    private class FreshWindow(val from: Instant, val to: Instant, val raw: List<RawEvent>)
    private val freshLock = Mutex()
    private var fresh: FreshWindow? = null
    private var lastFreshAt: Instant = Instant.DISTANT_PAST

    override fun registerServices() {
        publisher.service("calendar", "get_events", EntityServiceHandler { call ->
            val (from, to) = range(call)
            val events = eventsIn(from, to)
            // The whole response is capped (events, descriptions, total size): a feed cannot blow up an automation's variables.
            val shown = ArrayList<JsonElement>()
            var size = 0
            for (e in events.take(MAX_SERVICE_EVENTS)) {
                val j = eventJson(e)
                size += j.toString().length
                if (size > MAX_RESPONSE_CHARS) break
                shown += j
            }
            val body = JsonObject(mapOf("events" to JsonArray(shown)) + (if (shown.size < events.size) mapOf("truncated" to JsonPrimitive(true)) else emptyMap()))
            call.entityIds.associateWith { body as JsonElement }
        })
        publisher.service("calendar", "create_event", EntityServiceHandler { call -> createEvent(call); null })
    }

    // ------------------------------------------------------------------ data

    private suspend fun fetch(from: Instant, to: Instant) {
        val z = zone()
        if (mode == "caldav") {
            val client = dav ?: CalDavClient(http, url, config.username, config.password).also { dav = it }
            val cal = calendarUrl ?: client.findCalendar(config.options["calendar"]).url.also { calendarUrl = it }
            raw = client.events(cal, from, to).flatMap { ICal.parse(it, z) }
        } else {
            val r = http.request("GET", url, mapOf("Accept" to "text/calendar, */*"), timeoutMs = 20_000, maxBytes = ICal.MAX_BYTES)
            if (!r.ok) throw CalDavException("The calendar answered HTTP ${r.status}", r.status)
            raw = ICal.parse(r.body, z)
        }
        fetchedFrom = from; fetchedTo = to
    }

    /** Expanded events overlapping `[from, to)`; CalDAV outside the cached window is asked of the server. */
    private suspend fun eventsIn(from: Instant, to: Instant): List<CalEvent> {
        require(to > from) { "The end must be after the start" }
        require(to - from <= 366.days) { "At most 366 days can be queried" }
        if (mode == "caldav" && (from < fetchedFrom || to > fetchedTo)) {
            // One server query at a time (callers wait for it and share its result) and at most one per FRESH_MIN_GAP.
            freshLock.withLock {
                val now = clock.now()
                val cached = fresh
                if (cached != null && from >= cached.from && to <= cached.to) return ICal.expand(cached.raw, from, to, zone())
                if (now - lastFreshAt < FRESH_MIN_GAP) throw IllegalStateException("The calendar was queried a moment ago; try again in ${FRESH_MIN_GAP.inWholeSeconds} seconds or use a range within the next ${WINDOW_AHEAD.inWholeDays} days")
                lastFreshAt = now
                val client = dav ?: CalDavClient(http, url, config.username, config.password).also { dav = it }
                val cal = calendarUrl ?: client.findCalendar(config.options["calendar"]).url.also { calendarUrl = it }
                val parsed = client.events(cal, from, to).flatMap { ICal.parse(it, zone()) }
                fresh = FreshWindow(from, to, parsed)
                return ICal.expand(parsed, from, to, zone())
            }
        }
        return ICal.expand(raw, from, to, zone())
    }

    private suspend fun createEvent(call: ServiceCall) {
        if (mode != "caldav") throw IllegalStateException("This calendar is read-only (iCal URL)")
        val d = call.data
        val z = zone()
        val now = clock.now()
        fun text(k: String) = (d[k] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.ifBlank { null }
        val summary = text("summary") ?: throw IllegalArgumentException("summary is required")
        var start: Instant? = null; var end: Instant? = null; var startDate: LocalDate? = null; var endDate: LocalDate? = null
        when {
            d["start_date_time"] != null -> {
                start = parseWhen(d["start_date_time"], z) ?: throw IllegalArgumentException("Invalid start_date_time")
                end = parseWhen(d["end_date_time"], z) ?: (start + 1.hours)
                require(end > start) { "end_date_time must be after start_date_time" }
            }
            d["start_date"] != null -> {
                startDate = LocalDate.parse(text("start_date") ?: throw IllegalArgumentException("Invalid start_date"))
                endDate = text("end_date")?.let { LocalDate.parse(it) } ?: startDate.plus(1, DateTimeUnit.DAY)
                require(endDate > startDate) { "end_date must be after start_date" }
            }
            d["in"] is JsonObject -> {
                val inObj = d["in"] as JsonObject
                val weeks = (inObj["weeks"] as? JsonPrimitive)?.doubleOrNull ?: 0.0
                val days = (inObj["days"] as? JsonPrimitive)?.doubleOrNull ?: 0.0
                startDate = now.toLocalDateTime(z).date.plus((weeks * 7 + days).toInt(), DateTimeUnit.DAY)
                endDate = startDate.plus(1, DateTimeUnit.DAY)
            }
            else -> throw IllegalArgumentException("Give start_date_time, start_date or in")
        }
        val client = dav ?: CalDavClient(http, url, config.username, config.password).also { dav = it }
        val cal = calendarUrl ?: client.findCalendar(config.options["calendar"]).url.also { calendarUrl = it }
        val uid = com.homecore.smarthome.platform.secureRandomBytes(12).joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') } + "@homecore"
        client.createEvent(cal, uid.substringBefore('@'), ICal.buildEvent(uid.substringBefore('@') + "@homecore", summary, text("description"), text("location"), start, end, startDate, endDate, now))
        refreshNow.value++
    }

    // ------------------------------------------------------------------ loop

    override suspend fun CoroutineScope.run() {
        var failures = 0
        var nextFetch = Instant.DISTANT_PAST
        while (isActive) {
            val now = clock.now()
            if (now >= nextFetch || refreshNow.value != lastRefreshSeen) {
                lastRefreshSeen = refreshNow.value
                try {
                    fetch(now - WINDOW_BACK, now + WINDOW_AHEAD)
                    _health.value = IntegrationHealth.Online
                    failures = 0
                    nextFetch = now + refreshMs.milliseconds
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    failures++
                    _health.value = IntegrationHealth.Failed(safeMessage(e))
                    nextFetch = now + minOf((30L shl failures.coerceAtMost(5)), refreshMs / 1000).seconds
                    if (failures >= 3) publisher.markUnavailable()
                }
            }
            if (failures == 0 || raw.isNotEmpty()) publish(clock.now())
            val boundary = nextBoundary(clock.now())
            val target = listOfNotNull(boundary, nextFetch).min()
            val wait = (target - clock.now()).coerceAtLeast(1.seconds)
            delay(minOf(wait, 60.seconds))
        }
    }

    private var lastRefreshSeen = 0

    private fun nextBoundary(now: Instant): Instant? = try {
        val evs = ICal.expand(raw, now - 1.days, now + WINDOW_AHEAD, zone())
        evs.flatMap { listOf(it.start, it.end) }.filter { it > now }.minOrNull()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        null
    }

    /** Publishes the calendar entity; a feed that breaks expansion marks the integration failed instead of killing the loop. */
    private fun publish(now: Instant) {
        try {
            publishNow(now)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            _health.value = IntegrationHealth.Failed(safeMessage(e))
        }
    }

    private fun publishNow(now: Instant) {
        val z = zone()
        val evs = ICal.expand(raw, now - 1.days, now + WINDOW_AHEAD, z).filter { it.end > it.start || it.start >= now }
        val current = evs.firstOrNull { it.start <= now && now < it.end }
        val shown = current ?: evs.firstOrNull { it.start > now }
        val attrs = buildJsonObject {
            if (shown != null) {
                put("message", shown.summary.take(MAX_TEXT))
                put("all_day", shown.allDay)
                put("start_time", fmt(shown, shown.start, z)); put("end_time", fmt(shown, shown.end, z))
                shown.location?.let { put("location", it.take(MAX_TEXT)) }
                shown.description?.let { put("description", it.take(MAX_DESCRIPTION)) }
            }
            put("read_only", mode != "caldav")
            put("supported_features", if (mode == "caldav") 1 else 0)
        }
        publisher.sync(listOf(DeviceSpec("calendar", config.name, listOf(EntitySpec(LegacyKeys.MAIN, "calendar", if (current != null) States.ON else States.OFF, attrs)), manufacturer = if (mode == "caldav") "CalDAV" else "iCal")))
    }

    // ------------------------------------------------------------------ services

    private fun fmt(e: CalEvent, i: Instant, z: TimeZone): String =
        if (e.allDay) (if (i == e.end) e.endDate else e.startDate).toString() else i.toLocalDateTime(z).let { dt -> "${dt.date} ${pad(dt.hour)}:${pad(dt.minute)}:${pad(dt.second)}" }

    private fun pad(n: Int) = n.toString().padStart(2, '0')

    private fun eventJson(e: CalEvent): JsonObject = buildJsonObject {
        val z = zone()
        put("start", fmt(e, e.start, z)); put("end", fmt(e, e.end, z)); put("summary", e.summary.take(MAX_TEXT))
        e.description?.let { put("description", it.take(MAX_DESCRIPTION)) }; e.location?.let { put("location", it.take(MAX_TEXT)) }
        put("uid", e.uid)
    }

    private fun range(call: ServiceCall): Pair<Instant, Instant> {
        val z = zone()
        val now = clock.now()
        val from = parseWhen(call.data["start_date_time"], z) ?: now
        val to = parseWhen(call.data["end_date_time"], z) ?: parseDuration(call.data["duration"])?.let { from + it }
            ?: throw IllegalArgumentException("Give end_date_time or duration")
        return from to to
    }

    internal companion object {
        const val MAX_SERVICE_EVENTS = 1000
        const val MAX_RESPONSE_CHARS = 1_048_576
        const val MAX_DESCRIPTION = 1_000
        const val MAX_TEXT = 300
        val FRESH_MIN_GAP: Duration = 30.seconds
        val WINDOW_BACK: Duration = 7.days
        val WINDOW_AHEAD: Duration = 60.days

        /** ISO instant with offset, `YYYY-MM-DD[ T]HH:MM[:SS]` (local), or `YYYY-MM-DD` (start of that day). */
        fun parseWhen(e: JsonElement?, zone: TimeZone): Instant? {
            val s = (e as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.ifBlank { null } ?: return null
            runCatching { return Instant.parse(s) }
            val t = s.replace(' ', 'T')
            runCatching { return LocalDateTime.parse(if (t.length == 16) "$t:00" else t).toInstant(zone) }
            runCatching { return kotlinx.datetime.LocalDate.parse(t).let { LocalDateTime(it, kotlinx.datetime.LocalTime(0, 0)).toInstant(zone) } }
            throw IllegalArgumentException("Invalid date or time '$s'")
        }

        /** `{days: 1, hours: 2}` or `HH:MM:SS`. */
        fun parseDuration(e: JsonElement?): Duration? = when (e) {
            is JsonObject -> {
                fun n(k: String) = (e[k] as? JsonPrimitive)?.doubleOrNull ?: 0.0
                (n("days") * 86_400 + n("hours") * 3_600 + n("minutes") * 60 + n("seconds")).seconds
            }
            is JsonPrimitive -> if (e.isString) e.content.split(':').mapNotNull { it.toDoubleOrNull() }.takeIf { it.size == 3 }?.let { (it[0] * 3600 + it[1] * 60 + it[2]).seconds } else e.doubleOrNull?.seconds
            else -> null
        }
    }
}
