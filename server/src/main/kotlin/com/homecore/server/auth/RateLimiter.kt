package com.homecore.server.auth

/**
 * Fixed-window attempt counter per key (client address). [tryAcquire] counts the attempt and answers false once
 * [maxAttempts] were made in the current [windowMillis]. [allows] checks without counting, so a caller can count
 * only failures (see [hit]).
 *
 * Keys: an IPv6 address is keyed by its /64 prefix (one customer gets one budget, not 2^64). Memory is bounded: at
 * most [maxKeys] keys are tracked; when the map is full, expired windows go first and then the oldest window is
 * evicted, so a flood of spoofed keys cannot lock out new clients.
 */
class RateLimiter(
    private val maxAttempts: Int,
    private val windowMillis: Long,
    private val maxKeys: Int = 10_000,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private class Window(var start: Long, var count: Int)

    private val windows = HashMap<String, Window>()

    /** True when [key] still has budget in its current window. Does not count the attempt. */
    @Synchronized
    fun allows(key: String): Boolean {
        val t = now()
        val window = windows[normalizeKey(key)]?.takeIf { t - it.start < windowMillis } ?: return true
        return window.count < maxAttempts
    }

    /** Counts one attempt for [key] (no budget check). */
    @Synchronized
    fun hit(key: String) {
        val k = normalizeKey(key)
        val t = now()
        val window = windows[k]
        if (window == null || t - window.start >= windowMillis) {
            if (window == null && windows.size >= maxKeys) evict(t)
            windows[k] = Window(t, 1)
        } else {
            window.count++
        }
    }

    /** Counts the attempt and answers false when the budget was already spent. */
    @Synchronized
    fun tryAcquire(key: String): Boolean {
        if (!allows(key)) return false
        hit(key)
        return true
    }

    private fun evict(t: Long) {
        windows.entries.removeIf { t - it.value.start >= windowMillis }
        if (windows.size >= maxKeys) {
            val oldest = windows.minByOrNull { it.value.start }?.key
            if (oldest != null) windows.remove(oldest)
        }
    }

    companion object {
        /** IPv6 addresses collapse to their /64 prefix; anything else (IPv4, labels) is used as given. */
        fun normalizeKey(key: String): String {
            if (':' !in key || !IPV6_LITERAL.matches(key)) return key
            val bytes = runCatching { java.net.InetAddress.getByName(key).address }.getOrNull()
            if (bytes == null || bytes.size != 16) return key
            return "v6/64:" + bytes.take(8).joinToString("") { "%02x".format(it) }
        }

        private val IPV6_LITERAL = Regex("^[0-9A-Fa-f:.]+$")
    }
}

/**
 * Per-subject failure backoff (used per username on sign-in). After [threshold] consecutive failures the subject is
 * blocked for [baseMillis] × 2^(failures − threshold), capped at [maxMillis]. A success calls [reset]. Memory is
 * bounded like [RateLimiter]: the least recently failing subject is dropped first.
 */
class FailureBackoff(
    private val threshold: Int = 5,
    private val baseMillis: Long = 30_000,
    private val maxMillis: Long = 15 * 60_000,
    private val maxKeys: Int = 10_000,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private class State(var failures: Int, var lastFailure: Long, var blockedUntil: Long)

    private val states = HashMap<String, State>()

    @Synchronized
    fun isBlocked(key: String): Boolean {
        val s = states[key] ?: return false
        return now() < s.blockedUntil
    }

    @Synchronized
    fun recordFailure(key: String) {
        val t = now()
        val s = states[key] ?: run {
            if (states.size >= maxKeys) {
                states.entries.minByOrNull { it.value.lastFailure }?.key?.let(states::remove)
            }
            State(0, t, 0L).also { states[key] = it }
        }
        s.failures++
        s.lastFailure = t
        if (s.failures >= threshold) {
            val exponent = (s.failures - threshold).coerceAtMost(20)
            val delay = (baseMillis shl exponent).coerceAtMost(maxMillis)
            s.blockedUntil = t + delay
        }
    }

    @Synchronized
    fun reset(key: String) {
        states.remove(key)
    }
}
