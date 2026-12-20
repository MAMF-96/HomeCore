package com.homecore.smarthome.platform

/** The platform [SystemNotifier] (interface in :core): Android notification, desktop tray balloon, iOS local notification, web no-op. */
expect fun createSystemNotifier(): SystemNotifier
