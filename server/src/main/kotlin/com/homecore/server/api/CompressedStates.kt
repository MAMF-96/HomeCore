package com.homecore.server.api

import com.homecore.server.recorder.HistoryState
import com.homecore.smarthome.entity.EntityState
import kotlinx.datetime.Instant
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Home Assistant's compressed state format (`subscribe_entities`, `history/history_during_period`):
 * `s` state, `a` attributes, `c` context id, `lc` last changed, `lu` last updated (epoch seconds, fractional).
 */
object CompressedStates {

    fun ts(instant: Instant): Double = instant.epochSeconds + instant.nanosecondsOfSecond / 1_000_000_000.0

    /** Attributes with credentials removed (see [Redaction]). */
    fun redactedAttributes(state: EntityState): JsonObject = Redaction.element(state.attributes) as JsonObject

    /** A full compressed state for the initial `a` map of `subscribe_entities`. */
    fun full(state: EntityState): JsonObject = buildJsonObject {
        put("s", Redaction.string(state.state))
        put("a", redactedAttributes(state))
        put("c", state.context.id)
        put("lc", ts(state.lastChanged))
        put("lu", ts(state.lastUpdated))
    }

    /**
     * The `c` entry for one entity: `+` holds what was added or changed (`s`, `c`, `lc`, `lu`, changed `a` keys),
     * `-` lists attribute keys that were removed. Null when nothing visible changed.
     */
    fun diff(old: EntityState, new: EntityState): JsonObject? {
        val oldAttrs = redactedAttributes(old)
        val newAttrs = redactedAttributes(new)
        val plus = buildJsonObject {
            if (old.state != new.state) put("s", Redaction.string(new.state))
            if (old.context.id != new.context.id) put("c", new.context.id)
            if (old.lastChanged != new.lastChanged) put("lc", ts(new.lastChanged))
            if (old.lastUpdated != new.lastUpdated) put("lu", ts(new.lastUpdated))
            val changed = newAttrs.filter { (k, v) -> oldAttrs[k] != v }
            if (changed.isNotEmpty()) put("a", JsonObject(changed))
        }
        val removed = oldAttrs.keys.filter { it !in newAttrs }
        if (plus.isEmpty() && removed.isEmpty()) return null
        return buildJsonObject {
            if (plus.isNotEmpty()) put("+", plus)
            if (removed.isNotEmpty()) put("-", buildJsonObject { put("a", JsonArray(removed.map(::JsonPrimitive))) })
        }
    }

    /** `history/history_during_period` result: `{entity_id: [{s, a, lu, lc?}, …]}`. */
    fun history(rows: Map<String, List<HistoryState>>, minimalResponse: Boolean, noAttributes: Boolean): JsonObject = buildJsonObject {
        for ((entityId, list) in rows) {
            put(entityId, JsonArray(list.mapIndexed { index, row ->
                buildJsonObject {
                    put("s", row.state)
                    val withAttributes = !noAttributes && (!minimalResponse || index == 0)
                    if (withAttributes) put("a", row.attributes?.let { Redaction.element(it) } ?: JsonObject(emptyMap()))
                    put("lu", ts(row.lastUpdated))
                    if (row.lastChanged != row.lastUpdated) put("lc", ts(row.lastChanged))
                }
            }))
        }
    }

    /** REST `/api/history/period`: a list per entity of full HA state objects (minimal entries after the first). */
    fun restHistory(rows: Map<String, List<HistoryState>>, minimalResponse: Boolean, noAttributes: Boolean): JsonArray =
        JsonArray(rows.map { (entityId, list) ->
            JsonArray(list.mapIndexed { index, row ->
                if (minimalResponse && index > 0) {
                    buildJsonObject {
                        put("state", row.state)
                        put("last_changed", row.lastChanged.toString())
                    }
                } else {
                    buildJsonObject {
                        put("entity_id", entityId)
                        put("state", row.state)
                        put("attributes", if (noAttributes) JsonObject(emptyMap()) else row.attributes?.let { Redaction.element(it) } ?: JsonObject(emptyMap()))
                        put("last_changed", row.lastChanged.toString())
                        put("last_updated", row.lastUpdated.toString())
                    }
                }
            })
        })
}
