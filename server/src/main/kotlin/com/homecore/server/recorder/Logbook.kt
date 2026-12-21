package com.homecore.server.recorder

import com.homecore.smarthome.entity.Event
import com.homecore.smarthome.entity.EventTypes
import com.homecore.smarthome.entity.EntityState
import kotlinx.datetime.Instant
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** One line of the logbook. [message] is a verb (`triggered`, `started`) for events and null for state changes (the UI words those). */
data class LogbookEntry(
    val whenMs: Long,
    val entityId: String?,
    val name: String?,
    val domain: String?,
    val state: String?,
    val message: String?,
    val source: String? = null,
    val contextUserId: String? = null,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("when", whenMs / 1000.0)
        put("entity_id", entityId)
        put("name", name)
        put("domain", domain)
        put("state", state)
        put("message", message)
        put("source", source)
        put("context_user_id", contextUserId)
    }
}

/**
 * The logbook (HA `logbook/get_events`): state changes of entities (an entity's first row in the window is only its
 * baseline), `automation_triggered` and `script_started` events. Sensors that report a unit or a `state_class` change
 * every few seconds and would drown everything, so they are left out, as in HA; so are changes that only touch attributes.
 */
object Logbook {
    private val NOISY_DOMAINS = setOf("sun", "weather", "zone", "persistent_notification")

    fun isNoisy(entityId: String, attributes: JsonObject?): Boolean {
        val domain = entityId.substringBefore('.')
        if (domain in NOISY_DOMAINS) return true
        return attributes != null && (attributes["unit_of_measurement"] != null || attributes["state_class"] != null)
    }

    /** Entries between [start] and [end], oldest first; the newest [limit] when there are more. [visible] hides entities from this reader. */
    suspend fun query(
        recorder: Recorder,
        start: Instant,
        end: Instant,
        entityIds: List<String>? = null,
        limit: Int = 500,
        visible: (String) -> Boolean = { true },
    ): List<LogbookEntry> {
        val out = ArrayList<LogbookEntry>()
        val states = recorder.statesDuring(start, end, entityIds, includeStartState = true)
        for ((entityId, rows) in states) {
            if (!visible(entityId)) continue
            var previous: String? = null
            for ((i, r) in rows.withIndex()) {
                val baseline = i == 0 && r.lastUpdated == start
                if (!baseline && r.state != previous && !isNoisy(entityId, r.attributes)) {
                    out += LogbookEntry(
                        r.lastUpdated.toEpochMilliseconds(),
                        entityId, name(r.attributes, entityId), entityId.substringBefore('.'), r.state, null,
                    )
                }
                previous = r.state
            }
        }
        if (entityIds == null || entityIds.any { it.startsWith("automation.") || it.startsWith("script.") }) {
            for (e in recorder.eventsDuring(start, end)) {
                fromEvent(e.eventType, e.data, e.timeFired, e.contextId)?.let { en ->
                    if ((entityIds == null || en.entityId in entityIds) && (en.entityId == null || visible(en.entityId))) out += en.redacted(visible)
                }
            }
        }
        out.sortBy { it.whenMs }
        return if (out.size > limit) out.subList(out.size - limit, out.size).toList() else out
    }

    private val ENTITY_TOKEN = Regex("[a-z_]+\\.[a-z0-9_]+")

    /** Whether [text] names an entity [visible] hides (trigger descriptions read like `person.bob entered zone work`). */
    fun mentionsHidden(text: String?, visible: (String) -> Boolean): Boolean =
        text != null && ENTITY_TOKEN.findAll(text).any { !visible(it.value) }

    /** The entry without its `source` when that names an entity the reader may not see. */
    fun LogbookEntry.redacted(visible: (String) -> Boolean): LogbookEntry = if (mentionsHidden(source, visible)) copy(source = null) else this

    /** The logbook line for a bus event, or null when it is not logbook material. */
    fun fromEvent(type: String, data: JsonObject, at: Instant, contextId: String? = null): LogbookEntry? {
        fun s(k: String) = (data[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
        return when (type) {
            EventTypes.AUTOMATION_TRIGGERED -> LogbookEntry(at.toEpochMilliseconds(), s("entity_id"), s("name") ?: s("entity_id"), "automation", null, "triggered", s("source"))
            EventTypes.SCRIPT_STARTED -> LogbookEntry(at.toEpochMilliseconds(), s("entity_id"), s("name") ?: s("entity_id"), "script", null, "started")
            else -> null
        }
    }

    /** The logbook line for a live `state_changed` event, or null (not a real state change, noisy or removed). */
    fun fromStateChange(event: Event, visible: (String) -> Boolean = { true }): LogbookEntry? {
        if (event.type != EventTypes.STATE_CHANGED) return null
        val id = (event.data["entity_id"] as? JsonPrimitive)?.content ?: return null
        val new = event.data["new_state"] as? JsonObject ?: return null
        val old = event.data["old_state"] as? JsonObject
        val newState = (new["state"] as? JsonPrimitive)?.content ?: return null
        if (old != null && (old["state"] as? JsonPrimitive)?.content == newState) return null
        val attrs = new["attributes"] as? JsonObject
        if (isNoisy(id, attrs) || !visible(id)) return null
        return LogbookEntry(event.timeFired.toEpochMilliseconds(), id, name(attrs, id), id.substringBefore('.'), newState, null, contextUserId = event.context.userId)
    }

    private fun name(attrs: JsonObject?, entityId: String): String = (attrs?.get("friendly_name") as? JsonPrimitive)?.takeIf { it.isString }?.content ?: entityId

}
