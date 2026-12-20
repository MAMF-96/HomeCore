package com.homecore.smarthome.repository

import com.homecore.smarthome.entity.Context
import com.homecore.smarthome.entity.DeviceEntry
import com.homecore.smarthome.entity.EntityEntry
import com.homecore.smarthome.entity.EntityState
import kotlinx.datetime.Instant
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlin.math.roundToLong

/**
 * Pure helpers for the HomeCore server / Home Assistant WebSocket protocol used by [ServerSmartHomeRepository]:
 * the compressed `subscribe_entities` format, registry lists and pairing payloads. No I/O, so they are unit-tested.
 */
object HomeCoreServerProtocol {

    /**
     * Applies one `subscribe_entities` event to [states] and returns the new map: `a` adds/replaces full states,
     * `c` applies diffs (`+` added/changed `s`, `a`, `c`, `lc`, `lu`; `-` removed attribute keys), `r` removes.
     */
    fun applyEntityEvent(states: Map<String, EntityState>, event: JsonObject): Map<String, EntityState> {
        val next = LinkedHashMap(states)
        (event["a"] as? JsonObject)?.forEach { (entityId, value) ->
            val o = value as? JsonObject ?: return@forEach
            val lc = o.instant("lc") ?: Instant.fromEpochMilliseconds(0)
            next[entityId] = EntityState(
                entityId = entityId,
                state = o.str("s") ?: "unknown",
                attributes = o["a"] as? JsonObject ?: JsonObject(emptyMap()),
                lastChanged = lc,
                lastUpdated = o.instant("lu") ?: lc,
                context = contextOf(o["c"]) ?: Context(id = ""),
            )
        }
        (event["c"] as? JsonObject)?.forEach { (entityId, value) ->
            val old = next[entityId] ?: return@forEach
            val diff = value as? JsonObject ?: return@forEach
            val plus = diff["+"] as? JsonObject ?: JsonObject(emptyMap())
            val minus = (diff["-"] as? JsonObject)?.get("a") as? JsonArray
            var attrs: Map<String, JsonElement> = old.attributes
            (plus["a"] as? JsonObject)?.let { attrs = attrs + it }
            minus?.mapNotNull { (it as? JsonPrimitive)?.content }?.let { removed -> attrs = attrs - removed.toSet() }
            val lc = plus.instant("lc")
            next[entityId] = old.copy(
                state = plus.str("s") ?: old.state,
                attributes = JsonObject(attrs),
                lastChanged = lc ?: old.lastChanged,
                lastUpdated = plus.instant("lu") ?: lc ?: old.lastUpdated,
                context = contextOf(plus["c"]) ?: old.context,
            )
        }
        (event["r"] as? JsonArray)?.forEach { (it as? JsonPrimitive)?.content?.let(next::remove) }
        return next
    }

    /** `config/device_registry/list` entry → [DeviceEntry] (HomeCore extensions `hc_*` included when present). */
    fun deviceEntry(o: JsonObject): DeviceEntry? {
        val id = o.str("id") ?: return null
        return DeviceEntry(
            id = id,
            integrationId = (o["config_entries"] as? JsonArray)?.firstOrNull()?.let { (it as? JsonPrimitive)?.content },
            name = o.str("name") ?: id,
            nameAr = o.str("hc_name_ar"),
            nameByUser = o.str("name_by_user"),
            manufacturer = o.str("manufacturer"),
            model = o.str("model"),
            swVersion = o.str("sw_version"),
            areaId = o.str("area_id"),
            suggestedArea = o.str("suggested_area"),
            protocol = o.str("hc_protocol"),
            address = o.str("hc_address"),
            legacyType = o.str("hc_legacy_type"),
            disabled = o.str("disabled_by") != null,
        )
    }

    /** `config/entity_registry/list` entry → [EntityEntry]. */
    fun entityEntry(o: JsonObject): EntityEntry? {
        val entityId = o.str("entity_id") ?: return null
        return EntityEntry(
            entityId = entityId,
            uniqueId = o.str("unique_id") ?: entityId,
            platform = o.str("platform") ?: "",
            deviceId = o.str("device_id"),
            areaId = o.str("area_id"),
            name = o.str("name"),
            originalName = o.str("original_name"),
            translationKey = o.str("translation_key"),
            deviceClass = o.str("device_class"),
            unitOfMeasurement = o.str("unit_of_measurement"),
            icon = o.str("icon"),
            disabled = o.str("disabled_by") != null,
            hidden = o.str("hidden_by") != null,
        )
    }

    /** A parsed `homecore://pair?host=…&port=…&code=…` QR payload. */
    data class PairingPayload(val host: String, val port: Int, val code: String)

    /** Parses a pairing QR payload; null when [text] is not one. A bare code is not a payload (see the claim call). */
    fun parsePairingPayload(text: String): PairingPayload? {
        val trimmed = text.trim()
        if (!trimmed.startsWith("homecore://pair?")) return null
        val params = trimmed.substringAfter('?').split('&').associate { part ->
            decode(part.substringBefore('=')) to decode(part.substringAfter('=', ""))
        }
        val host = params["host"]?.takeIf { it.isNotBlank() } ?: return null
        val port = params["port"]?.toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
        val code = params["code"]?.takeIf { it.isNotBlank() } ?: return null
        return PairingPayload(host, port, code)
    }

    /** Minimal `application/x-www-form-urlencoded` decoding (`%XX`, `+`). */
    private fun decode(s: String): String {
        val bytes = ArrayList<Byte>()
        var i = 0
        while (i < s.length) {
            val ch = s[i]
            when {
                ch == '+' -> { bytes += ' '.code.toByte(); i++ }
                ch == '%' && i + 2 < s.length -> {
                    val hex = s.substring(i + 1, i + 3).toIntOrNull(16)
                    if (hex != null) { bytes += hex.toByte(); i += 3 } else { bytes += '%'.code.toByte(); i++ }
                }
                else -> { ch.toString().encodeToByteArray().forEach { bytes += it }; i++ }
            }
        }
        return bytes.toByteArray().decodeToString()
    }

    private fun contextOf(e: JsonElement?): Context? = when (e) {
        is JsonPrimitive -> if (e.isString) Context(id = e.content) else null
        is JsonObject -> (e["id"] as? JsonPrimitive)?.content?.let { Context(id = it) }
        else -> null
    }

    private fun JsonObject.str(k: String): String? = (this[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
    private fun JsonObject.instant(k: String): Instant? =
        (this[k] as? JsonPrimitive)?.doubleOrNull?.let { Instant.fromEpochMilliseconds((it * 1000).roundToLong()) }
}
