package com.homecore.server.notify

import com.homecore.smarthome.entity.slugify
import com.homecore.smarthome.notify.NotificationCenter
import com.homecore.smarthome.notify.NotifyException
import com.homecore.smarthome.notify.NotifyMessage
import com.homecore.smarthome.notify.notificationActions
import com.homecore.smarthome.presence.LocationThrottle
import com.homecore.smarthome.presence.PresenceSystem
import com.homecore.smarthome.storage.KeyValueStore
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onStart
import kotlinx.datetime.Instant
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** A phone or tablet running the app, registered by its user. */
@Serializable
data class MobileDevice(
    val id: String,
    val name: String,
    val userId: String?,
    val tracker: String,
    val appVersion: String? = null,
    val registeredAt: String,
)

/**
 * The mobile app companion: registers phones (each gets `notify.mobile_app_<name>` and a `device_tracker.*`), takes their
 * location reports (throttled per device) and pushes notifications to them over the app's own WebSocket connection. There is
 * no FCM or APNs here: a phone that is not connected (app closed) cannot be reached, so undelivered notifications wait in a
 * small queue (at most [MAX_QUEUED], [QUEUE_TTL_MS] old) and are delivered the next time the app subscribes.
 *
 * A device belongs to the user who registered it: only that user (or an admin for listing and removal) can subscribe to its
 * notifications, report its location or remove it.
 */
class MobileService(
    private val center: NotificationCenter,
    private val presence: PresenceSystem,
    private val store: KeyValueStore,
    private val now: () -> Instant = { kotlinx.datetime.Clock.System.now() },
    private val throttle: LocationThrottle = LocationThrottle(),
) {
    private var devices: Map<String, MobileDevice> = load()
    private class Outbox {
        val live = MutableSharedFlow<JsonObject>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        val subscribers = AtomicInteger(0)
        val queue = ArrayDeque<Pair<Long, JsonObject>>()
    }
    private val outboxes = ConcurrentHashMap<String, Outbox>()
    private val removers = HashMap<String, () -> Unit>()
    /** The `notify.<name>` target each device holds (decided once at registration, so it stays stable and unique). */
    private val targetNames = HashMap<String, String>()
    private val log = org.slf4j.LoggerFactory.getLogger("homecore.server.mobile")

    /** A notification delivered to a phone: only these (and only the actions they offered) can be answered, once, within [DELIVERED_TTL_MS]. */
    private class Delivered(val actions: Set<String>, val tag: String?, val atMs: Long)
    private val delivered = ConcurrentHashMap<String, java.util.LinkedHashMap<String, Delivered>>()

    @Serializable private data class Doc(val version: Int = 1, val devices: List<MobileDevice> = emptyList())

    /** Registers every saved device's target. One damaged entry is logged and skipped, never fatal. */
    fun start() {
        for (d in devices.values.sortedBy { it.registeredAt }) {
            try { registerTarget(d) } catch (e: Exception) { log.warn("Skipping mobile device {}: {}", d.id.take(8), e.javaClass.simpleName) }
        }
    }

    fun devices(userId: String?, isAdmin: Boolean): List<MobileDevice> = devices.values.filter { isAdmin || it.userId == userId }

    /** Registers or updates the device [deviceId] of [userId]. Another user's device id is refused. */
    fun register(userId: String?, deviceId: String, name: String, appVersion: String?): MobileDevice {
        if (!ID.matches(deviceId)) throw NotifyException("Invalid device_id")
        val cleanName = name.trim().take(64).ifEmpty { throw NotifyException("device_name is required") }
        val existing = devices[deviceId]
        if (existing != null && existing.userId != userId) throw NotifyException("This device is registered to another user")
        if (existing == null && devices.values.count { it.userId == userId } >= MAX_DEVICES_PER_USER) throw NotifyException("At most $MAX_DEVICES_PER_USER devices per user")
        val tracker = presence.registerTracker(cleanName, userId, existing?.tracker)
        val device = MobileDevice(deviceId, cleanName, userId, tracker, appVersion?.take(32), existing?.registeredAt ?: now().toString())
        synchronized(this) {
            devices = devices + (deviceId to device)
            save()
        }
        registerTarget(device)
        // The user's person (when they have one) follows this phone.
        userId?.let { uid ->
            presence.persons().firstOrNull { it.userId == uid }?.let { p ->
                if (tracker !in p.deviceTrackers) presence.upsertPerson(p.copy(deviceTrackers = p.deviceTrackers + tracker))
            }
        }
        return device
    }

    fun unregister(userId: String?, isAdmin: Boolean, deviceId: String): Boolean {
        val d = devices[deviceId] ?: return false
        if (!isAdmin && d.userId != userId) throw NotifyException("Not your device")
        synchronized(this) { devices = devices - deviceId; save() }
        removers.remove(deviceId)?.invoke()
        targetNames.remove(deviceId)
        outboxes.remove(deviceId)
        delivered.remove(deviceId)
        return true
    }

    private fun own(userId: String?, deviceId: String): MobileDevice {
        val d = devices[deviceId] ?: throw NotifyException("Unknown device")
        if (d.userId != userId) throw NotifyException("Not your device")
        return d
    }

    /** Applies a location report. Returns false when it was throttled (too soon after the last one and barely moved). */
    fun updateLocation(userId: String?, deviceId: String, lat: Double, lon: Double, accuracy: Double, battery: Int?): Boolean {
        val d = own(userId, deviceId)
        // Validate first: an invalid report must not count against the throttle or touch the tracker.
        if (!lat.isFinite() || !lon.isFinite() || !accuracy.isFinite() || lat !in -90.0..90.0 || lon !in -180.0..180.0 || accuracy < 0) throw NotifyException("Invalid location")
        if (battery != null && battery !in 0..100) throw NotifyException("Invalid battery level")
        if (!throttle.allow(deviceId, lat, lon, now().toEpochMilliseconds())) return false
        try {
            presence.reportLocation(d.tracker, lat, lon, accuracy, battery)
        } catch (e: IllegalArgumentException) {
            throw NotifyException(e.message ?: "Invalid location")
        }
        return true
    }

    /**
     * A tap on an action of notification [notificationId]. Accepted only for a notification that was delivered to this very
     * phone, offered that action, and has not been answered yet (a second tap, an unknown id, another action or an old
     * notification is refused). The event carries the user who tapped as its context.
     */
    fun actionPressed(userId: String?, deviceId: String, action: String, notificationId: String?) {
        own(userId, deviceId)
        val id = notificationId?.takeIf { it.isNotBlank() } ?: throw NotifyException("notification_id is required")
        val entry = synchronized(delivered) {
            val box = delivered[deviceId]
            val e = box?.get(id)
            if (e == null || e.atMs < now().toEpochMilliseconds() - DELIVERED_TTL_MS || action !in e.actions) throw NotifyException("Unknown notification or action")
            box.remove(id)
            e
        }
        try {
            center.actionPressed(action, entry.tag, deviceId, com.homecore.smarthome.entity.Context(userId = userId), id)
        } catch (e: IllegalArgumentException) { throw NotifyException(e.message ?: "Invalid action") }
    }

    /** Notifications for [deviceId]: first the queued ones, then live ones, until the collector stops. */
    fun subscribe(userId: String?, deviceId: String): Flow<JsonObject> {
        own(userId, deviceId)
        val box = outboxes.getOrPut(deviceId) { Outbox() }
        return flow {
            val backlog = synchronized(box.queue) {
                val cutoff = now().toEpochMilliseconds() - QUEUE_TTL_MS
                val items = box.queue.filter { it.first >= cutoff }.map { it.second }
                box.queue.clear()
                items
            }
            backlog.forEach { emit(it) }
            emitAll(box.live)
        }.onStart { box.subscribers.incrementAndGet() }.onCompletion { box.subscribers.decrementAndGet() }
    }

    /**
     * `mobile_app_<name>`, with the name cut so the whole target is at most 64 characters. A name held by another device
     * (or by any other target) is never taken: the device id's tail is added, then more of it.
     */
    private fun chooseTargetName(d: MobileDevice): String {
        val base = "mobile_app_" + slugify(d.name).ifEmpty { "phone" }.take(MAX_SLUG)
        val idPart = d.id.lowercase().filter { it.isLetterOrDigit() }
        val taken = center.targetNames().toSet() - (targetNames[d.id] ?: "") + targetNames.filterKeys { it != d.id }.values
        if (base !in taken) return base
        for (n in intArrayOf(4, 8, 16, 32)) {
            val candidate = base.take(64 - 1 - minOf(n, idPart.length)) + "_" + idPart.takeLast(n)
            if (candidate !in taken) return candidate
        }
        return ("mobile_app_" + idPart).take(64)
    }

    private fun registerTarget(d: MobileDevice) {
        removers.remove(d.id)?.invoke()
        val name = chooseTargetName(d)
        targetNames[d.id] = name
        removers[d.id] = center.registerTarget(name, d.userId) { m -> push(d.id, m) }
    }

    private suspend fun push(deviceId: String, m: NotifyMessage) {
        val box = outboxes.getOrPut(deviceId) { Outbox() }
        val nowMs = now().toEpochMilliseconds()
        synchronized(delivered) {
            val mine = delivered.getOrPut(deviceId) { java.util.LinkedHashMap() }
            mine.values.removeIf { it.atMs < nowMs - DELIVERED_TTL_MS }
            mine[m.context.id] = Delivered(m.data.notificationActions().map { it.first }.toSet(), (m.data["tag"] as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it.isString }?.content?.take(128), nowMs)
            while (mine.size > MAX_DELIVERED) mine.remove(mine.keys.first())
        }
        val payload = buildJsonObject {
            put("id", m.context.id)
            put("title", m.title)
            put("message", m.message)
            put("data", m.data)
            put("actions", m.actionsJson())
            put("sent_at", now().toString())
        }
        if (box.subscribers.get() > 0) box.live.emit(payload) else synchronized(box.queue) {
            box.queue.addLast(now().toEpochMilliseconds() to payload)
            while (box.queue.size > MAX_QUEUED) box.queue.removeFirst()
        }
    }

    private fun load(): Map<String, MobileDevice> =
        store.read(KEY)?.let { runCatching { json.decodeFromString(Doc.serializer(), it).devices }.getOrNull() }.orEmpty().associateBy { it.id }

    private fun save() { store.write(KEY, json.encodeToString(Doc.serializer(), Doc(devices = devices.values.toList()))) }


    companion object {
        const val KEY = "server.mobile_devices"
        const val MAX_QUEUED = 50
        const val QUEUE_TTL_MS = 24L * 3600 * 1000
        /** How long a delivered notification's actions can still be answered. */
        const val DELIVERED_TTL_MS = 24L * 3600 * 1000
        const val MAX_DELIVERED = 200
        const val MAX_DEVICES_PER_USER = 10
        /** `notify.mobile_app_` + this many characters of the slug stays within the 64-character target name limit. */
        private const val MAX_SLUG = 40
        private val ID = Regex("[A-Za-z0-9_\\-]{8,64}")
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    }
}
