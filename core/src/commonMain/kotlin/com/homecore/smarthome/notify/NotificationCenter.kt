package com.homecore.smarthome.notify

import com.homecore.smarthome.entity.Context
import com.homecore.smarthome.entity.EntityRuntime
import com.homecore.smarthome.entity.ServiceCall
import com.homecore.smarthome.storage.KeyValueStore
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** A message to deliver through one `notify.<target>`. [data] carries platform options (`actions`, `tag`, `url`, …). */
data class NotifyMessage(val title: String?, val message: String, val data: JsonObject = JsonObject(emptyMap()), val context: Context = Context())

/** Delivers a message to one target (email, webhook, a phone, …). Failures are exceptions with a user-readable message. */
fun interface NotifySender {
    suspend fun send(message: NotifyMessage)
}

/** A rejected notification (bad input). */
class NotifyException(message: String) : Exception(message)

/** One entry of the persistent-notification list (the bell in the app). */
@Serializable
data class PersistentNotification(
    val id: String,
    val title: String? = null,
    val message: String,
    val createdAt: String,
)

/**
 * The notify platform: `notify.<target>` services over registered [NotifySender]s, `notify.notify` (the default
 * targets, else [fallback]) and persistent notifications as `persistent_notification.<id>` entities (state `notifying`)
 * with the `persistent_notification.create` / `dismiss` / `dismiss_all` services. Persistent notifications survive a
 * restart ([store]) and are capped at [MAX_PERSISTENT]; a new one beyond the cap drops the oldest.
 *
 * Actionable notifications: `data.actions` is a list of `{action, title}` buttons. A phone that shows them reports a tap
 * with [actionPressed], which fires the `mobile_app_notification_action` event for automations.
 */
class NotificationCenter(
    private val runtime: EntityRuntime,
    private val store: KeyValueStore?,
    /** Also called by `notify.notify` when no target is marked default (the app: the system notification). */
    private val fallback: ((title: String?, message: String) -> Unit)? = null,
) {
    private val lock = com.homecore.smarthome.platform.PlatformLock()
    private var list: List<PersistentNotification> = load()
    private val targets = LinkedHashMap<String, Registered>()
    private var defaults: Set<String> = emptySet()
    private var started = false

    private class Registered(val sender: NotifySender, val unregister: () -> Unit)

    @Serializable private data class Doc(val version: Int = 1, val items: List<PersistentNotification> = emptyList())

    /** Registers the services and publishes the saved persistent notifications. Idempotent. */
    fun start() {
        if (started) return
        started = true
        val s = runtime.services
        s.register("persistent_notification", "create") { call -> create(call.data.text("message") ?: throw NotifyException("message is required"), call.data.text("title"), call.data.text("notification_id")) }
        s.register("persistent_notification", "dismiss") { call ->
            dismiss(call.data.text("notification_id") ?: throw NotifyException("notification_id is required"))
        }
        s.register("persistent_notification", "dismiss_all") { dismissAll() }
        s.register("notify", "notify") { call -> sendDefault(NotifyMessage(call.data.text("title"), requireMessage(call), call.data.obj("data"), call.context)) }
        // Through the server API only admins send notifications (or create / dismiss the bell's entries); automations are unaffected.
        for (svc in listOf("create", "dismiss", "dismiss_all")) s.restrictToAdmins("persistent_notification", svc)
        s.restrictToAdmins("notify", "notify")
        list.forEach(::publish)
    }

    // ------------------------------------------------------------------ persistent

    fun notifications(): List<PersistentNotification> = list

    /** Creates a persistent notification (or replaces the one with [notificationId]); returns its id. */
    fun create(message: String, title: String? = null, notificationId: String? = null): String {
        validate(title, message)
        val id = notificationId?.also { require(ID.matches(it)) { "Invalid notification_id" } } ?: "n" + runtime.time.now().toEpochMilliseconds().toString(36) + counter()
        val n = PersistentNotification(id, title, message, runtime.time.now().toString())
        lock.locked {
            val without = list.filter { it.id != id }
            val next = (without + n).let { if (it.size > MAX_PERSISTENT) it.drop(it.size - MAX_PERSISTENT) else it }
            (list - next.toSet()).filter { it.id != id }.forEach { runtime.states.remove("persistent_notification.${it.id}") }
            list = next
            save()
        }
        publish(n)
        return id
    }

    fun dismiss(id: String): Boolean {
        val had = lock.locked {
            val h = list.any { it.id == id }
            if (h) { list = list.filter { it.id != id }; save() }
            h
        }
        if (had) runtime.states.remove("persistent_notification.$id")
        return had
    }

    fun dismissAll() {
        val old = lock.locked { list.also { list = emptyList(); save() } }
        old.forEach { runtime.states.remove("persistent_notification.${it.id}") }
    }

    private fun publish(n: PersistentNotification) {
        runtime.states.set("persistent_notification.${n.id}", "notifying", buildJsonObject {
            put("notification_id", n.id)
            put("title", n.title)
            put("message", n.message)
            put("created_at", n.createdAt)
        })
    }

    // ------------------------------------------------------------------ targets

    /** `notify.<name>` calls [sender]. Replaces a target of the same name. Returns a function that removes it. */
    fun registerTarget(name: String, ownerUserId: String? = null, sender: NotifySender): () -> Unit {
        require(NAME.matches(name)) { "Invalid notify target '$name'" }
        lock.locked { targets.remove(name)?.unregister?.invoke() }
        runtime.services.register("notify", name) { call -> sender.send(NotifyMessage(call.data.text("title"), requireMessage(call), call.data.obj("data"), call.context)) }
        // API callers need to be admins, except the owner of a phone for the phone's own target.
        runtime.services.restrictToAdmins("notify", name, ownerUserId)
        val reg = Registered(sender) { runtime.services.unregister("notify", name) }
        lock.locked { targets[name] = reg }
        return { lock.locked { if (targets[name] === reg) { targets.remove(name); reg.unregister() } } }
    }

    fun removeTarget(name: String) {
        lock.locked { targets.remove(name)?.unregister?.invoke() }
    }

    fun targetNames(): List<String> = lock.locked { targets.keys.toList() }

    /** Targets `notify.notify` sends to. */
    fun setDefaultTargets(names: Set<String>) { defaults = names }

    suspend fun send(target: String, message: NotifyMessage) {
        validate(message.title, message.message)
        val reg = lock.locked { targets[target] } ?: throw NotifyException("Unknown notify target '$target'")
        reg.sender.send(message)
    }

    private suspend fun sendDefault(message: NotifyMessage) {
        validate(message.title, message.message)
        val chosen = lock.locked { defaults.mapNotNull { targets[it] } }
        if (chosen.isNotEmpty()) {
            var failure: Exception? = null
            for (t in chosen) try { t.sender.send(message) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { if (failure == null) failure = e }
            failure?.let { throw it }
        } else {
            // No default target: the app's own notification (when it has one) and a persistent notification for the bell.
            fallback?.invoke(message.title, message.message)
            create(message.message, message.title)
        }
    }

    // ------------------------------------------------------------------ actions

    /**
     * A tap on an action button: fires `mobile_app_notification_action` with the action, the tag, the phone and the
     * notification it belongs to. The caller (the mobile service) has already checked that the notification was delivered
     * to that phone and offered the action.
     */
    fun actionPressed(action: String, tag: String?, deviceId: String?, context: Context = Context(), notificationId: String? = null) {
        require(action.isNotBlank() && action.length <= 128) { "Invalid action" }
        runtime.bus.fire(ACTION_EVENT, buildJsonObject {
            put("action", action)
            put("tag", tag)
            put("device_id", deviceId)
            put("notification_id", notificationId)
        }, context)
    }

    // ------------------------------------------------------------------ helpers

    private fun requireMessage(call: ServiceCall): String = call.data.text("message") ?: throw NotifyException("message is required")

    private fun validate(title: String?, message: String) {
        if (message.isBlank()) throw NotifyException("message is empty")
        if (message.length > MAX_MESSAGE) throw NotifyException("message is longer than $MAX_MESSAGE characters")
        if (title != null && title.length > MAX_TITLE) throw NotifyException("title is longer than $MAX_TITLE characters")
    }

    private var seq = 0
    private fun counter(): String = lock.locked { (seq++).toString(36) }

    private fun load(): List<PersistentNotification> =
        store?.read(KEY)?.let { runCatching { json.decodeFromString(Doc.serializer(), it).items }.getOrNull() }.orEmpty()

    private fun save() { store?.write(KEY, json.encodeToString(Doc.serializer(), Doc(items = list))) }

    companion object {
        const val KEY = "core.persistent_notifications"
        const val ACTION_EVENT = "mobile_app_notification_action"
        const val MAX_PERSISTENT = 100
        const val MAX_MESSAGE = 4096
        const val MAX_TITLE = 256
        private val ID = Regex("[A-Za-z0-9_\\-]{1,64}")
        private val NAME = Regex("[a-z0-9_]{1,64}")
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

        private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
        private fun JsonObject.obj(key: String): JsonObject = this[key] as? JsonObject ?: JsonObject(emptyMap())
    }
}

/** The `actions` of a notification's data: `[{action, title}]`, at most 3, strings only (others are dropped). */
fun JsonObject.notificationActions(): List<Pair<String, String>> =
    ((this["actions"] as? JsonArray) ?: JsonArray(emptyList())).mapNotNull { e ->
        val o = e as? JsonObject ?: return@mapNotNull null
        val a = (o["action"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() && it.length <= 128 } ?: return@mapNotNull null
        val t = (o["title"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.take(64) ?: a
        a to t
    }.take(3)
