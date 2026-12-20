package com.homecore.smarthome.platform

/**
 * A lock for non-suspending code (the trace step list, the run controller). JVM and Android use a monitor, iOS an
 * `NSLock` and wasm, which is single-threaded, runs the block as it is. Not re-entrant on iOS: do not nest calls.
 */
expect class PlatformLock() {
    fun <T> locked(block: () -> T): T
}
