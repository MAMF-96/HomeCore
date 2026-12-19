package com.homecore.smarthome.platform

import kotlinx.coroutines.flow.Flow

/**
 * OS-level notifications (Android notification channel "Camera discovery", desktop tray balloon,
 * iOS local notification). The web build is a no-op.
 */
interface SystemNotifier {
    /** Shows a notification; silently does nothing if the OS permission was not granted. */
    fun notify(title: String, body: String)

    /** Asks the user for the notification permission where the OS needs one (Android 13+, iOS). Idempotent. */
    fun requestPermission()
}

object NoOpSystemNotifier : SystemNotifier {
    override fun notify(title: String, body: String) = Unit
    override fun requestPermission() = Unit
}

expect fun createSystemNotifier(): SystemNotifier

/**
 * Emits an identity of the current network (the local IPv4, or null when offline / unknown) right away on
 * collection and again whenever it may have changed. Android: ConnectivityManager callback. Desktop / iOS:
 * poll every 30 s. Web: never emits. Collectors should apply `distinctUntilChanged()`.
 */
expect fun networkChanges(): Flow<String?>
