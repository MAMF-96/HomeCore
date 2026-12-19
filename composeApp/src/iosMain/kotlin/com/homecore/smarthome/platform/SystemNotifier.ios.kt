package com.homecore.smarthome.platform

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import platform.UserNotifications.UNAuthorizationOptionAlert
import platform.UserNotifications.UNAuthorizationOptionSound
import platform.UserNotifications.UNMutableNotificationContent
import platform.UserNotifications.UNNotificationRequest
import platform.UserNotifications.UNUserNotificationCenter

/** Local notification via UNUserNotificationCenter (shown while the app is in the background). */
private object IosSystemNotifier : SystemNotifier {
    private val center get() = UNUserNotificationCenter.currentNotificationCenter()

    override fun requestPermission() {
        center.requestAuthorizationWithOptions(UNAuthorizationOptionAlert or UNAuthorizationOptionSound) { _, _ -> }
    }

    override fun notify(title: String, body: String) {
        val content = UNMutableNotificationContent().apply { setTitle(title); setBody(body) }
        val request = UNNotificationRequest.requestWithIdentifier("camera_discovery", content, null)
        center.addNotificationRequest(request) { _ -> }
    }
}

actual fun createSystemNotifier(): SystemNotifier = IosSystemNotifier

// iOS has no cheap reachability callback from common Kotlin: poll (localIpv4() is null there until getifaddrs is bound).
actual fun networkChanges(): Flow<String?> = flow {
    while (true) {
        emit(localIpv4())
        delay(30_000)
    }
}
