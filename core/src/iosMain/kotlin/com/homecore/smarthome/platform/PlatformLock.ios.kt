package com.homecore.smarthome.platform

import platform.Foundation.NSLock

actual class PlatformLock actual constructor() {
    private val lock = NSLock()
    actual fun <T> locked(block: () -> T): T {
        lock.lock()
        try { return block() } finally { lock.unlock() }
    }
}
