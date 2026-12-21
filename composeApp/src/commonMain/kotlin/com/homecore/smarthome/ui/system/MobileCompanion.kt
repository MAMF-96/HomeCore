package com.homecore.smarthome.ui.system

import com.homecore.smarthome.hub.HubApi
import com.homecore.smarthome.platform.SystemNotifier
import com.homecore.smarthome.platform.secureRandomBytes
import com.homecore.smarthome.storage.PreferencesStorage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.StateFlow as KStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** A push the server sent to this phone, with its action buttons. */
data class PushItem(val id: String, val title: String?, val message: String, val actions: List<Pair<String, String>>, val tag: String?)

/**
 * This app as a mobile companion of a HomeCore server: it registers a device (which also creates the device_tracker that
 * persons can own), listens for pushes over the existing WebSocket and shows them as system notifications. There is no
 * FCM or APNs: a push only reaches the app while it runs and is connected (the server queues up to 50 for 24 hours).
 * Location reports are sent with [reportLocation] by platforms that provide a location source (none is wired yet).
 */
class MobileCompanion(
    private val scope: CoroutineScope,
    private val prefs: PreferencesStorage,
    private val notifier: SystemNotifier,
    private val toast: (String) -> Unit,
    private val deviceName: () -> String,
) {
    private val _recent = MutableStateFlow<List<PushItem>>(emptyList())
    val recent: KStateFlow<List<PushItem>> get() = _recent

    private val deviceId: String by lazy {
        prefs.readBlob(KEY)?.takeIf { it.length >= 8 } ?: secureRandomBytes(12).joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }.also { prefs.writeBlob(KEY, it) }
    }

    /** Follows [hub]: registers and subscribes while it is a connected server hub; stops (and retries later) otherwise. */
    fun start(hubs: StateFlow<HubApi>) {
        scope.launch {
            hubs.collectLatest { hub ->
                if (hub.kind != "server") return@collectLatest
                while (true) {
                    try {
                        hub.command("homecore/mobile/register", buildJsonObject { put("device_id", deviceId); put("device_name", deviceName()); put("app_version", "1") })
                        hub.subscribe("homecore/mobile/subscribe_notifications", buildJsonObject { put("device_id", deviceId) }).collect { onPush(it) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) { }
                    delay(15_000)
                }
            }
        }
    }

    private fun onPush(p: JsonObject) {
        val title = (p["title"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val message = (p["message"] as? JsonPrimitive)?.content ?: return
        val actions = (p["actions"] as? JsonArray)?.mapNotNull { a -> (a as? JsonObject)?.let { o -> (o["action"] as? JsonPrimitive)?.content?.let { act -> act to ((o["title"] as? JsonPrimitive)?.content ?: act) } } }.orEmpty()
        val tag = ((p["data"] as? JsonObject)?.get("tag") as? JsonPrimitive)?.content
        val item = PushItem((p["id"] as? JsonPrimitive)?.content ?: message.hashCode().toString(), title, message, actions, tag)
        _recent.value = (listOf(item) + _recent.value).take(10)
        notifier.notify(title ?: "HomeCore", message)
        toast(listOfNotNull(title, message).joinToString(": "))
    }

    /** The user pressed an action button of [item]: tells the server (it fires `mobile_app_notification_action`; it accepts only an action that notification offered, once). */
    suspend fun pressAction(hub: HubApi, item: PushItem, action: String) {
        hub.command("homecore/mobile/notification_action", buildJsonObject { put("device_id", deviceId); put("action", action); put("notification_id", item.id) })
        _recent.value = _recent.value.filter { it.id != item.id }
    }

    /** Sends a location fix (throttled by the server; only admins and the owner of this phone ever see it). */
    suspend fun reportLocation(hub: HubApi, lat: Double, lon: Double, accuracy: Double, battery: Int?) {
        hub.command("homecore/mobile/update_location", buildJsonObject {
            put("device_id", deviceId); put("latitude", lat); put("longitude", lon); put("accuracy", accuracy); battery?.let { put("battery", it) }
        })
    }

    companion object { private const val KEY = "app.device_id" }
}
