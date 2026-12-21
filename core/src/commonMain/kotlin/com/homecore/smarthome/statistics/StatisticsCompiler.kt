package com.homecore.smarthome.statistics

import kotlin.math.max
import kotlin.math.min

/** How a numeric sensor is aggregated (its `state_class`). */
enum class StateClass(val wire: String) {
    MEASUREMENT("measurement"), TOTAL("total"), TOTAL_INCREASING("total_increasing");

    /** Sensors that keep a running sum (energy meters, water) rather than a mean. */
    val isTotal: Boolean get() = this != MEASUREMENT

    companion object {
        fun parse(s: String?): StateClass? = entries.firstOrNull { it.wire == s }
    }
}

/** One recorded value: [atMs] epoch milliseconds, [lastReset] the sensor's `last_reset` attribute (for `total`). */
data class Sample(val atMs: Long, val value: Double, val lastReset: String? = null)

/** Statistics of one period starting at [startMs]. [mean]/[min]/[max] for measurements; [state]/[sum] for totals. */
data class StatPoint(
    val startMs: Long,
    val mean: Double? = null,
    val min: Double? = null,
    val max: Double? = null,
    val state: Double? = null,
    val sum: Double? = null,
    val lastReset: String? = null,
)

/**
 * Pure statistics maths (HA's recorder statistics): [measurement] (time-weighted mean, min, max), [total] (running sum
 * with reset handling) and [aggregate] (5-minute points into an hour, hours into a day).
 */
object StatisticsCompiler {
    /**
     * Statistics of a measurement over `[startMs, endMs)`. [prior] is the value the sensor had when the period began
     * (the last sample before it); samples are the ones inside the period. The mean is weighted by how long each
     * value was current; a period with neither prior value nor samples has no statistics (null).
     */
    fun measurement(startMs: Long, endMs: Long, prior: Double?, samples: List<Sample>): StatPoint? {
        require(endMs > startMs) { "empty period" }
        val inside = samples.filter { it.atMs in startMs until endMs && it.value.isFinite() }.sortedBy { it.atMs }
        // (time, value) steps; the first starts the period when a prior value is known.
        val steps = ArrayList<Pair<Long, Double>>()
        if (prior != null && prior.isFinite()) steps += startMs to prior
        inside.forEach { steps += it.atMs to it.value }
        if (steps.isEmpty()) return null
        var weighted = 0.0
        var total = 0L
        var lo = Double.POSITIVE_INFINITY
        var hi = Double.NEGATIVE_INFINITY
        for (i in steps.indices) {
            val (t, v) = steps[i]
            val until = if (i + 1 < steps.size) steps[i + 1].first else endMs
            val d = max(0L, until - t)
            weighted += v * d
            total += d
            lo = min(lo, v)
            hi = max(hi, v)
        }
        val mean = if (total > 0) weighted / total else steps.last().second
        return StatPoint(startMs, mean = mean, min = lo, max = hi)
    }

    /** Running totals carried from one period to the next. */
    data class TotalState(val state: Double?, val sum: Double, val lastReset: String?)

    /**
     * Statistics of a total over `[startMs, endMs)` given the totals after the previous period. [StateClass.TOTAL_INCREASING]
     * treats a drop of more than 10% as a meter reset (the new reading counts from zero) and ignores smaller drops as noise;
     * [StateClass.TOTAL] resets when the sensor's `last_reset` changes and otherwise follows the reading, up or down.
     * The first reading ever seen sets the baseline without adding to the sum. Returns null when nothing changed and nothing is carried.
     */
    fun total(startMs: Long, endMs: Long, type: StateClass, carry: TotalState, samples: List<Sample>): Pair<StatPoint, TotalState>? {
        require(type.isTotal) { "not a total" }
        val inside = samples.filter { it.atMs in startMs until endMs && it.value.isFinite() }.sortedBy { it.atMs }
        if (inside.isEmpty() && carry.state == null) return null
        var prev = carry.state
        var sum = carry.sum
        var reset = carry.lastReset
        for (s in inside) {
            val p = prev
            if (p != null) {
                sum += when (type) {
                    StateClass.TOTAL_INCREASING -> if (s.value >= p) s.value - p else if (s.value < p * 0.9) s.value else 0.0
                    else -> if (s.lastReset != null && s.lastReset != reset) s.value else s.value - p
                }
            }
            if (s.lastReset != null) reset = s.lastReset
            prev = s.value
        }
        val state = TotalState(prev, sum, reset)
        return StatPoint(startMs, state = prev, sum = sum, lastReset = reset) to state
    }

    /** Folds consecutive [points] (equal length) into one period starting at [startMs]: mean of means, min of mins, max of maxes, last state and sum. */
    fun aggregate(startMs: Long, points: List<StatPoint>): StatPoint? {
        if (points.isEmpty()) return null
        val means = points.mapNotNull { it.mean }
        val last = points.last()
        return StatPoint(
            startMs,
            mean = if (means.isEmpty()) null else means.sum() / means.size,
            min = points.mapNotNull { it.min }.minOrNull(),
            max = points.mapNotNull { it.max }.maxOrNull(),
            state = points.mapNotNull { it.state }.lastOrNull(),
            sum = points.mapNotNull { it.sum }.lastOrNull(),
            lastReset = last.lastReset,
        )
    }
}
