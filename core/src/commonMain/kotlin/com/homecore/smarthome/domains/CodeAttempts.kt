package com.homecore.smarthome.domains

import com.homecore.smarthome.platform.PlatformLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.int

/**
 * Failed-code lockouts for one lock or alarm panel. Counters are kept per caller (`user|source`) and once more for the
 * whole panel ([PANEL_KEY], with a higher limit), so rotating user ids does not get around the limit.
 *
 * Every attempt is reserved before its code is verified ([begin]) and settled afterwards ([end]): a guess that is still
 * being checked counts against the limit, so parallel guesses cannot overshoot it. A key that reaches its limit is
 * locked for [Policy.baseLockoutSeconds], doubled for each repeat lockout (at most [MAX_LOCKOUT_SECONDS]). A failure
 * count is forgotten after [FAILURE_WINDOW_MS] without a failure, and the lockout level after [LEVEL_DECAY_MS] without a
 * lockout. A correct code clears its caller's counters. Thread-safe; [toJson] / [restore] keep the counters across restarts.
 */
class CodeAttempts(var policy: Policy = Policy()) {
    data class Policy(val maxAttempts: Int = 5, val baseLockoutSeconds: Int = 60)

    /** Outcome of [begin]: the attempt may proceed (settle it with [end]), or the caller is locked out until [untilMs]. */
    sealed interface Attempt {
        class Allowed internal constructor(internal val keys: List<String>) : Attempt
        class LockedOut(val untilMs: Long) : Attempt
    }

    private class Counter(
        var failures: Int = 0,
        var inFlight: Int = 0,
        var level: Int = 0,
        var lockedUntil: Long = 0,
        var lastFailure: Long = 0,
    )

    private val lock = PlatformLock()
    private val counters = LinkedHashMap<String, Counter>()

    /** Refuses (a lockout, or a key at its limit) or reserves one attempt on each of [keys] (non-empty). */
    fun begin(keys: List<String>, nowMs: Long): Attempt = lock.locked {
        prune(nowMs)
        val until = keys.maxOf { counters[it]?.lockedUntil ?: 0L }
        if (until > nowMs) return@locked Attempt.LockedOut(until)
        for (k in keys) {
            val c = counters.getOrPut(k) { Counter() }
            if (c.failures + c.inFlight >= limit(k)) {
                lockOut(c, nowMs)
                return@locked Attempt.LockedOut(c.lockedUntil)
            }
        }
        for (k in keys) counters.getValue(k).inFlight++
        Attempt.Allowed(keys)
    }

    /** Settles an [Attempt.Allowed] from [begin]: a correct code clears the caller's counters, a wrong one counts. */
    fun end(attempt: Attempt.Allowed, correct: Boolean, nowMs: Long) = lock.locked {
        for (k in attempt.keys) {
            val c = counters[k] ?: continue
            c.inFlight = (c.inFlight - 1).coerceAtLeast(0)
            if (correct) {
                if (k != PANEL_KEY) { c.failures = 0; c.level = 0; c.lockedUntil = 0 }
            } else {
                c.failures++
                c.lastFailure = nowMs
                if (c.failures >= limit(k)) lockOut(c, nowMs)
            }
        }
        prune(nowMs)
    }

    /** The end of the latest lockout still running at [nowMs], or null. */
    fun lockedUntil(nowMs: Long): Long? = lock.locked {
        counters.values.maxOfOrNull { it.lockedUntil }?.takeIf { it > nowMs }
    }

    /** Clears every counter and lockout (admin recovery). */
    fun clear() = lock.locked { counters.clear() }

    fun toJson(): JsonObject = lock.locked {
        buildJsonObject {
            for ((k, c) in counters) {
                if (c.failures == 0 && c.level == 0 && c.lockedUntil == 0L) continue
                put(k, buildJsonObject {
                    put("failures", JsonPrimitive(c.failures)); put("level", JsonPrimitive(c.level))
                    put("locked_until_ms", JsonPrimitive(c.lockedUntil)); put("last_failure_ms", JsonPrimitive(c.lastFailure))
                })
            }
        }
    }

    fun restore(json: JsonObject?) = lock.locked {
        counters.clear()
        json?.forEach { (k, v) ->
            val o = v as? JsonObject ?: return@forEach
            counters[k] = Counter(
                failures = o["failures"]?.jsonPrimitive?.int ?: 0,
                level = o["level"]?.jsonPrimitive?.int ?: 0,
                lockedUntil = o["locked_until_ms"]?.jsonPrimitive?.long ?: 0L,
                lastFailure = o["last_failure_ms"]?.jsonPrimitive?.long ?: 0L,
            )
        }
    }

    private fun limit(key: String) = if (key == PANEL_KEY) policy.maxAttempts * PANEL_FACTOR else policy.maxAttempts

    private fun lockOut(c: Counter, nowMs: Long) {
        c.level = (c.level + 1).coerceAtMost(20)
        val seconds = (policy.baseLockoutSeconds.toLong() shl (c.level - 1).coerceAtMost(20)).coerceAtMost(MAX_LOCKOUT_SECONDS)
        c.lockedUntil = nowMs + seconds * 1000
        c.failures = 0
    }

    private fun prune(nowMs: Long) {
        val it = counters.values.iterator()
        while (it.hasNext()) {
            val c = it.next()
            if (c.lockedUntil <= nowMs && c.lastFailure + FAILURE_WINDOW_MS < nowMs) c.failures = 0
            if (c.lockedUntil > 0 && c.lockedUntil + LEVEL_DECAY_MS < nowMs) c.level = 0
            if (c.failures == 0 && c.level == 0 && c.inFlight == 0 && c.lockedUntil <= nowMs) it.remove()
        }
    }

    companion object {
        const val PANEL_KEY = "*"
        const val MAX_LOCKOUT_SECONDS = 900L
        const val FAILURE_WINDOW_MS = 10 * 60_000L
        const val LEVEL_DECAY_MS = 60 * 60_000L
        private const val PANEL_FACTOR = 4

        /** The keys one caller is counted under: its own (user + transport), and the panel-wide key. */
        fun keysFor(userId: String?, source: String?): List<String> = listOf("${userId ?: "-"}|${source ?: "-"}", PANEL_KEY)
    }
}
