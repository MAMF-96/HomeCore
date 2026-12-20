package com.homecore.smarthome.platform

/** wasm runs on one thread: nothing to guard against. */
actual class PlatformLock actual constructor() {
    actual fun <T> locked(block: () -> T): T = block()
}
