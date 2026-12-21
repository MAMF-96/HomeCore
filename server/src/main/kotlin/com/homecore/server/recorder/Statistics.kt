package com.homecore.server.recorder

import com.homecore.smarthome.statistics.Sample
import com.homecore.smarthome.statistics.StatPoint
import com.homecore.smarthome.statistics.StateClass
import com.homecore.smarthome.statistics.StatisticsCompiler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.Instant
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atStartOfDayIn
import kotlinx.datetime.plus
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.slf4j.LoggerFactory
import java.sql.Connection
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/** A sensor with long-term statistics. */
data class StatisticMeta(val statisticId: String, val unit: String?, val stateClass: StateClass, val name: String?)

/** A statistics request that would return more than the server is willing to build (answered as `too_large`). */
class StatisticsTooLargeException(message: String) : Exception(message)

/** One statistics row of a period, with the change of the sum since the previous period. */
data class StatRow(val startMs: Long, val endMs: Long, val point: StatPoint, val change: Double?)

/**
 * Long-term statistics (HA's recorder statistics) kept next to the states: every five minutes the sensors that report a
 * `state_class` (`measurement`, `total`, `total_increasing`) are compiled into `statistics_short_term` rows (mean/min/max,
 * or state and running sum), every hour those fold into `statistics`. Statistics are never purged with the states, so
 * energy and temperature history outlives the 10-day state history. The maths lives in [StatisticsCompiler].
 *
 * A server that was down catches up the slots it missed (up to [CATCH_UP], bounded by the states still kept) when it starts.
 */
class Statistics(
    private val recorder: Recorder,
    private val now: () -> Instant = { kotlinx.datetime.Clock.System.now() },
    /** Most rows one [during] call reads (all statistic ids together); more is a [StatisticsTooLargeException]. */
    private val maxRows: Int = MAX_ROWS,
) {
    private val log = LoggerFactory.getLogger("homecore.server.statistics")
    private val json = Json { ignoreUnknownKeys = true }

    // ------------------------------------------------------------------ compiling

    private class Row(val entityId: String, val state: String, val attrs: JsonObject?, val atMs: Long)

    private fun JsonObject?.str(key: String): String? = (this?.get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

    /** Compiles the 5-minute slot starting at [slotStart] (epoch ms, aligned); returns the sensors that got a row. Idempotent: a slot is rewritten, never doubled. */
    suspend fun compileSlot(slotStart: Long): Int {
        val end = slotStart + SLOT_MS
        val (inside, prior) = recorder.read { c -> loadStates(c, slotStart, end) }
        val grouped = inside.groupBy { it.entityId }
        val perEntity: Map<String, List<Row>> = grouped + prior.keys.filter { it !in grouped.keys }.associateWith { emptyList<Row>() }
        return recorder.write { c ->
            var written = 0
            for ((entityId, rows) in perEntity) {
                val attrs = rows.lastOrNull()?.attrs ?: prior[entityId]?.attrs
                val cls = StateClass.parse(attrs.str("state_class")) ?: continue
                val metaId = upsertMeta(c, StatisticMeta(entityId, attrs.str("unit_of_measurement"), cls, attrs.str("friendly_name")))
                val samples = rows.mapNotNull { r -> r.state.toDoubleOrNull()?.let { Sample(r.atMs, it, r.attrs.str("last_reset")) } }
                val point = if (!cls.isTotal) {
                    val priorValue = prior[entityId]?.state?.toDoubleOrNull()
                    StatisticsCompiler.measurement(slotStart, end, priorValue, samples)?.let { it.copy(state = samples.lastOrNull()?.value ?: priorValue) }
                } else {
                    val carry = carryBefore(c, metaId, slotStart)
                    StatisticsCompiler.total(slotStart, end, cls, carry, samples)?.first
                }
                if (point != null) { putRow(c, "statistics_short_term", metaId, point); written++ }
            }
            written
        }
    }

    /** Rows (all states with a `state_class`) inside [start, end) and the last one before [start] (within a day), per entity. */
    private fun loadStates(c: Connection, start: Long, end: Long): Pair<List<Row>, Map<String, Row>> {
        val inside = ArrayList<Row>()
        c.prepareStatement(
            """SELECT m.entity_id, s.state, a.shared_attrs, s.last_updated_ts FROM states s
               JOIN states_meta m ON m.metadata_id = s.metadata_id JOIN state_attributes a ON a.attributes_id = s.attributes_id
               WHERE s.last_updated_ts >= ? AND s.last_updated_ts < ? AND a.shared_attrs LIKE '%"state_class"%'
               ORDER BY m.entity_id, s.last_updated_ts, s.state_id""",
        ).use { st ->
            st.setDouble(1, start / 1000.0); st.setDouble(2, end / 1000.0)
            st.executeQuery().use { rs -> while (rs.next()) inside += row(rs) }
        }
        val prior = HashMap<String, Row>()
        c.prepareStatement(
            """SELECT m.entity_id, s.state, a.shared_attrs, s.last_updated_ts FROM states s
               JOIN (SELECT metadata_id, MAX(last_updated_ts) AS mx FROM states WHERE last_updated_ts < ? AND last_updated_ts >= ? GROUP BY metadata_id) t
                 ON s.metadata_id = t.metadata_id AND s.last_updated_ts = t.mx
               JOIN states_meta m ON m.metadata_id = s.metadata_id JOIN state_attributes a ON a.attributes_id = s.attributes_id
               WHERE a.shared_attrs LIKE '%"state_class"%'""",
        ).use { st ->
            st.setDouble(1, start / 1000.0); st.setDouble(2, (start - PRIOR_WINDOW_MS) / 1000.0)
            st.executeQuery().use { rs -> while (rs.next()) row(rs).let { prior[it.entityId] = it } }
        }
        return inside to prior
    }

    private fun row(rs: java.sql.ResultSet) = Row(
        rs.getString(1), rs.getString(2) ?: "",
        rs.getString(3)?.let { runCatching { json.parseToJsonElement(it).jsonObject }.getOrNull() },
        Math.round(rs.getDouble(4) * 1000.0),
    )

    private fun upsertMeta(c: Connection, m: StatisticMeta): Long {
        c.prepareStatement(
            """INSERT INTO statistics_meta(statistic_id, unit, state_class, name) VALUES (?,?,?,?)
               ON CONFLICT(statistic_id) DO UPDATE SET unit = excluded.unit, state_class = excluded.state_class, name = excluded.name""",
        ).use { st ->
            st.setString(1, m.statisticId); st.setString(2, m.unit); st.setString(3, m.stateClass.wire); st.setString(4, m.name)
            st.executeUpdate()
        }
        return c.prepareStatement("SELECT metadata_id FROM statistics_meta WHERE statistic_id = ?").use { st ->
            st.setString(1, m.statisticId)
            st.executeQuery().use { it.next(); it.getLong(1) }
        }
    }

    private fun carryBefore(c: Connection, metaId: Long, before: Long): StatisticsCompiler.TotalState =
        c.prepareStatement("SELECT state, sum, last_reset FROM statistics_short_term WHERE metadata_id = ? AND start_ts < ? ORDER BY start_ts DESC LIMIT 1").use { st ->
            st.setLong(1, metaId); st.setLong(2, before / 1000)
            st.executeQuery().use { rs ->
                if (rs.next()) {
                    val state = rs.getDouble(1).takeUnless { rs.wasNull() }
                    StatisticsCompiler.TotalState(state, rs.getDouble(2), rs.getString(3))
                } else StatisticsCompiler.TotalState(null, 0.0, null)
            }
        }

    private fun putRow(c: Connection, table: String, metaId: Long, p: StatPoint) {
        c.prepareStatement("INSERT OR REPLACE INTO $table(metadata_id, start_ts, mean, min, max, state, sum, last_reset) VALUES (?,?,?,?,?,?,?,?)").use { st ->
            st.setLong(1, metaId); st.setLong(2, p.startMs / 1000)
            fun d(i: Int, v: Double?) { if (v == null) st.setNull(i, java.sql.Types.REAL) else st.setDouble(i, v) }
            d(3, p.mean); d(4, p.min); d(5, p.max); d(6, p.state); d(7, p.sum)
            st.setString(8, p.lastReset)
            st.executeUpdate()
        }
    }

    /** Folds the twelve 5-minute rows of the hour starting at [hourStart] (epoch ms) into `statistics`. */
    suspend fun compileHour(hourStart: Long): Int = recorder.write { c ->
        var written = 0
        val ids = c.createStatement().use { st -> st.executeQuery("SELECT metadata_id FROM statistics_meta").use { rs -> buildList { while (rs.next()) add(rs.getLong(1)) } } }
        for (id in ids) {
            val points = shortTerm(c, id, hourStart, hourStart + HOUR_MS)
            StatisticsCompiler.aggregate(hourStart, points)?.let { putRow(c, "statistics", id, it); written++ }
        }
        written
    }

    private fun shortTerm(c: Connection, metaId: Long, from: Long, to: Long): List<StatPoint> =
        c.prepareStatement("SELECT start_ts, mean, min, max, state, sum, last_reset FROM statistics_short_term WHERE metadata_id = ? AND start_ts >= ? AND start_ts < ? ORDER BY start_ts").use { st ->
            st.setLong(1, metaId); st.setLong(2, from / 1000); st.setLong(3, to / 1000)
            st.executeQuery().use { rs -> buildList { while (rs.next()) add(pointOf(rs)) } }
        }

    private fun pointOf(rs: java.sql.ResultSet): StatPoint {
        fun d(i: Int) = rs.getDouble(i).takeUnless { rs.wasNull() }
        return StatPoint(rs.getLong(1) * 1000, d(2), d(3), d(4), d(5), d(6), rs.getString(7))
    }

    /** Compiles every finished slot from the last one stored (at most [CATCH_UP] back) up to now, then the hours they complete. */
    suspend fun catchUp() {
        val nowMs = now().toEpochMilliseconds()
        val lastSlot = recorder.read { c -> c.createStatement().use { st -> st.executeQuery("SELECT MAX(start_ts) FROM statistics_short_term").use { rs -> rs.next(); rs.getLong(1).takeUnless { rs.wasNull() } } } }
        val from = maxOf((lastSlot?.let { it * 1000 + SLOT_MS } ?: (nowMs - CATCH_UP_MS)), nowMs - CATCH_UP_MS).let { it / SLOT_MS * SLOT_MS }
        val currentSlot = nowMs / SLOT_MS * SLOT_MS
        var slot = from
        while (slot < currentSlot) { compileSlot(slot); slot += SLOT_MS }
        var hour = from / HOUR_MS * HOUR_MS
        while (hour + HOUR_MS <= currentSlot) { compileHour(hour); hour += HOUR_MS }
    }

    /** Catches up, then compiles each slot a few seconds after it ends. */
    fun start(scope: CoroutineScope) {
        scope.launch {
            runCatching { catchUp() }.onFailure { if (it is CancellationException) throw it; log.warn("Statistics catch-up failed", it) }
            while (true) {
                val nowMs = now().toEpochMilliseconds()
                val nextSlotEnd = (nowMs / SLOT_MS + 1) * SLOT_MS
                delay((nextSlotEnd - nowMs).coerceAtLeast(0) + 5.seconds.inWholeMilliseconds)
                runCatching {
                    val slot = nextSlotEnd - SLOT_MS
                    compileSlot(slot)
                    if (nextSlotEnd % HOUR_MS == 0L) compileHour(nextSlotEnd - HOUR_MS)
                }.onFailure { if (it is CancellationException) throw it; log.warn("Statistics compile failed", it) }
            }
        }
    }

    // ------------------------------------------------------------------ queries

    suspend fun list(): List<StatisticMeta> = recorder.read { c ->
        c.createStatement().use { st ->
            st.executeQuery("SELECT statistic_id, unit, state_class, name FROM statistics_meta ORDER BY statistic_id").use { rs ->
                buildList { while (rs.next()) add(StatisticMeta(rs.getString(1), rs.getString(2), StateClass.parse(rs.getString(3)) ?: StateClass.MEASUREMENT, rs.getString(4))) }
            }
        }
    }

    /**
     * Statistics of [ids] between [start] and [end]. [period] is `5minute`, `hour`, `day`, `week` or `month`; days, weeks (from
     * Monday) and months are cut in [zone]. `change` is the growth of the sum from the previous period (null for measurements).
     */
    suspend fun during(start: Instant, end: Instant, ids: List<String>, period: String, zone: TimeZone = TimeZone.UTC): Map<String, List<StatRow>> {
        require(period in PERIODS) { "Invalid period" }
        if (period == "5minute" && (end - start).inWholeMilliseconds > MAX_5MIN_SPAN_MS) throw StatisticsTooLargeException("At most 10 days per request for 5minute statistics")
        val step = if (period == "5minute") SLOT_MS else HOUR_MS
        // Start at the beginning of the period `start` falls in, so the first (partial) period is complete.
        val from = bucketOf(start.toEpochMilliseconds(), period, zone, step).first / 1000
        return recorder.read { c ->
            val out = LinkedHashMap<String, List<StatRow>>()
            var budget = maxRows
            for (id in ids) {
                val metaId = c.prepareStatement("SELECT metadata_id FROM statistics_meta WHERE statistic_id = ?").use { st ->
                    st.setString(1, id); st.executeQuery().use { if (it.next()) it.getLong(1) else null }
                } ?: continue
                val table = if (period == "5minute") "statistics_short_term" else "statistics"
                // The last row before the window gives the first period its change (one row, not a long look-back).
                val before = c.prepareStatement("SELECT start_ts, mean, min, max, state, sum, last_reset FROM $table WHERE metadata_id = ? AND start_ts < ? ORDER BY start_ts DESC LIMIT 1").use { st ->
                    st.setLong(1, metaId); st.setLong(2, from)
                    st.executeQuery().use { rs -> buildList { while (rs.next()) add(pointOf(rs)) } }
                }
                val inside = c.prepareStatement("SELECT start_ts, mean, min, max, state, sum, last_reset FROM $table WHERE metadata_id = ? AND start_ts >= ? AND start_ts < ? ORDER BY start_ts LIMIT ?").use { st ->
                    st.setLong(1, metaId); st.setLong(2, from); st.setLong(3, end.epochSeconds); st.setInt(4, budget + 1)
                    st.executeQuery().use { rs -> buildList { while (rs.next()) add(pointOf(rs)) } }
                }
                budget -= inside.size
                if (budget < 0) throw StatisticsTooLargeException("The request would return more than $maxRows rows; ask for a shorter range or a longer period")
                val rows = before + inside
                out[id] = group(rows, period, zone, start.toEpochMilliseconds())
            }
            out
        }
    }

    private fun group(rows: List<StatPoint>, period: String, zone: TimeZone, fromMs: Long): List<StatRow> {
        val step = if (period == "5minute") SLOT_MS else HOUR_MS
        val buckets = LinkedHashMap<Long, MutableList<StatPoint>>()
        val ends = HashMap<Long, Long>()
        for (p in rows) {
            val (s, e) = bucketOf(p.startMs, period, zone, step)
            buckets.getOrPut(s) { mutableListOf() } += p
            ends[s] = e
        }
        var previousSum: Double? = null
        val result = ArrayList<StatRow>()
        for ((s, pts) in buckets) {
            val agg = StatisticsCompiler.aggregate(s, pts) ?: continue
            val change = agg.sum?.let { sum -> previousSum?.let { sum - it } }
            previousSum = agg.sum ?: previousSum
            if (s >= fromMs - (ends[s]!! - s) + 1 && ends[s]!! > fromMs) result += StatRow(s, ends[s]!!, agg, change)
        }
        return result
    }

    private fun bucketOf(ms: Long, period: String, zone: TimeZone, step: Long): Pair<Long, Long> {
        if (period == "5minute" || period == "hour") { val s = ms / step * step; return s to s + step }
        val local = Instant.fromEpochMilliseconds(ms).toLocalDateTime(zone).date
        val first: LocalDate
        val next: LocalDate
        when (period) {
            "day" -> { first = local; next = local.plus(DatePeriod(days = 1)) }
            "week" -> { first = local.plus(DatePeriod(days = -(local.dayOfWeek.ordinal))); next = first.plus(DatePeriod(days = 7)) }
            else -> { first = LocalDate(local.year, local.monthNumber, 1); next = first.plus(1, DateTimeUnit.MONTH) }
        }
        return first.atStartOfDayIn(zone).toEpochMilliseconds() to next.atStartOfDayIn(zone).toEpochMilliseconds()
    }

    companion object {
        const val SLOT_MS = 5 * 60 * 1000L
        const val HOUR_MS = 60 * 60 * 1000L
        /** `5minute` statistics are asked for at most this long a span. */
        const val MAX_5MIN_SPAN_MS = 10L * 24 * HOUR_MS
        /** Rows one request may read in total (across all its statistic ids). */
        const val MAX_ROWS = 50_000
        private const val PRIOR_WINDOW_MS = 24 * HOUR_MS
        private val CATCH_UP = 24.hours
        private val CATCH_UP_MS = CATCH_UP.inWholeMilliseconds
        val PERIODS = setOf("5minute", "hour", "day", "week", "month")
    }
}
