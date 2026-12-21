package com.homecore.server.api

/**
 * A sliding-window limit: at most [limit] events in any [windowMs]. One instance per WebSocket connection, so a single
 * client cannot flood the heavy commands (Assist matching, speech pipelines) even when it is signed in.
 */
class SlidingWindowLimiter(
    private val limit: Int,
    private val windowMs: Long,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val stamps = ArrayDeque<Long>()

    /** True when the event may proceed (and is counted); false when the window is full. */
    @Synchronized
    fun tryAcquire(): Boolean {
        val now = clock()
        while (stamps.isNotEmpty() && now - stamps.first() >= windowMs) stamps.removeFirst()
        if (stamps.size >= limit) return false
        stamps.addLast(now)
        return true
    }
}

/** Commands that run matching or speech and so are limited per connection (see [SlidingWindowLimiter]). */
internal val HEAVY_COMMANDS = setOf("conversation/process", "assist_pipeline/run")

/** Per connection: 5 heavy commands per second. */
internal const val HEAVY_COMMANDS_PER_SECOND = 5
