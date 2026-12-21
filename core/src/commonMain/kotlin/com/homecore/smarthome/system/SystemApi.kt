package com.homecore.smarthome.system

import com.homecore.smarthome.entity.Area
import com.homecore.smarthome.entity.EntityRuntime
import com.homecore.smarthome.entity.Floor
import com.homecore.smarthome.entity.Label
import com.homecore.smarthome.entity.StateMachine
import com.homecore.smarthome.entity.slugify
import com.homecore.smarthome.presence.Person
import com.homecore.smarthome.presence.PresenceSystem
import com.homecore.smarthome.presence.Zone
import com.homecore.smarthome.presence.toJson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/** A command that was refused; [code] is the WebSocket error code (`unauthorized`, `not_found`, `invalid_format`). */
class SystemApiException(val code: String, message: String) : Exception(message)

/** Who is asking: registry, zone and person writes need an admin. */
data class Caller(val isAdmin: Boolean, val userId: String? = null)

/**
 * Registry, zone and person management shared by the server (WebSocket commands) and the app's embedded hub, so both
 * behave alike. [handle] returns the command's result, or null when [type] is not one of [COMMANDS].
 * Updates follow HA: a field that is absent stays as it is, a field that is `null` clears it.
 */
class SystemApi(private val runtime: EntityRuntime, private val presence: PresenceSystem?) {
    private val reg get() = runtime.registries

    fun handle(type: String, msg: JsonObject, caller: Caller): JsonElement? {
        if (type !in COMMANDS) return null
        if (type in WRITES && !caller.isAdmin) throw SystemApiException("unauthorized", "Admin access required")
        return when (type) {
            "config/area_registry/list" -> JsonArray(reg.areas.value.values.map { it.toJson() })
            "config/device_registry/list" -> JsonArray(reg.devices.value.values.map { d ->
                buildJsonObject {
                    put("id", d.id); put("name", d.name); put("name_by_user", d.nameByUser); put("manufacturer", d.manufacturer)
                    put("model", d.model); put("area_id", d.areaId); put("disabled_by", if (d.disabled) "user" else null)
                    put("labels", strings(d.labels))
                }
            })
            "config/entity_registry/list" -> JsonArray(reg.entities.value.values.map { e ->
                buildJsonObject {
                    put("entity_id", e.entityId); put("unique_id", e.uniqueId); put("platform", e.platform); put("device_id", e.deviceId)
                    put("area_id", e.areaId); put("name", e.name); put("original_name", e.originalName); put("icon", e.icon)
                    put("device_class", e.deviceClass); put("unit_of_measurement", e.unitOfMeasurement)
                    put("disabled_by", if (e.disabled) "user" else null); put("hidden_by", if (e.hidden) "user" else null)
                    put("labels", strings(e.labels))
                }
            })
            "config/floor_registry/list" -> JsonArray(reg.floors.value.values.map { it.toJson() })
            "config/floor_registry/create" -> {
                val name = name(msg)
                reg.upsertFloor(Floor(freeId(name, reg.floors.value.keys), name, msg.int("level"), msg.str("icon"))).toJson()
            }
            "config/floor_registry/update" -> {
                val cur = reg.floor(id(msg, "floor_id")) ?: notFound("Floor")
                reg.upsertFloor(cur.copy(
                    name = if ("name" in msg) name(msg) else cur.name,
                    level = if ("level" in msg) msg.int("level") else cur.level,
                    icon = if ("icon" in msg) msg.str("icon") else cur.icon,
                )).toJson()
            }
            "config/floor_registry/delete" -> { reg.floor(id(msg, "floor_id")) ?: notFound("Floor"); reg.removeFloor(id(msg, "floor_id")); JsonNull }
            "config/label_registry/list" -> JsonArray(reg.labels.value.values.map { it.toJson() })
            "config/label_registry/create" -> {
                val name = name(msg)
                reg.upsertLabel(Label(freeId(name, reg.labels.value.keys), name, msg.str("color"), msg.str("icon"), msg.str("description"))).toJson()
            }
            "config/label_registry/update" -> {
                val cur = reg.label(id(msg, "label_id")) ?: notFound("Label")
                reg.upsertLabel(cur.copy(
                    name = if ("name" in msg) name(msg) else cur.name,
                    color = if ("color" in msg) msg.str("color") else cur.color,
                    icon = if ("icon" in msg) msg.str("icon") else cur.icon,
                    description = if ("description" in msg) msg.str("description") else cur.description,
                )).toJson()
            }
            "config/label_registry/delete" -> { reg.label(id(msg, "label_id")) ?: notFound("Label"); reg.removeLabel(id(msg, "label_id")); JsonNull }
            "config/area_registry/create" -> {
                val name = name(msg)
                msg.str("floor_id")?.let { if (reg.floor(it) == null) notFound("Floor") }
                reg.upsertArea(Area(freeId(name, reg.areas.value.keys), name, msg.str("floor_id"), msg.str("icon"), msg.strings("aliases"))).toJson()
            }
            "config/area_registry/update" -> {
                val cur = reg.area(id(msg, "area_id")) ?: notFound("Area")
                if ("floor_id" in msg) msg.str("floor_id")?.let { if (reg.floor(it) == null) notFound("Floor") }
                reg.upsertArea(cur.copy(
                    name = if ("name" in msg) name(msg) else cur.name,
                    floorId = if ("floor_id" in msg) msg.str("floor_id") else cur.floorId,
                    icon = if ("icon" in msg) msg.str("icon") else cur.icon,
                    aliases = if ("aliases" in msg) msg.strings("aliases") else cur.aliases,
                )).toJson()
            }
            "config/area_registry/delete" -> { reg.area(id(msg, "area_id")) ?: notFound("Area"); reg.removeArea(id(msg, "area_id")); JsonNull }
            "config/device_registry/update" -> {
                val cur = reg.device(id(msg, "device_id")) ?: notFound("Device")
                if ("area_id" in msg) msg.str("area_id")?.let { if (reg.area(it) == null) notFound("Area") }
                val labels = if ("labels" in msg) msg.strings("labels").also(::checkLabels) else cur.labels
                val next = cur.copy(
                    nameByUser = if ("name_by_user" in msg) msg.str("name_by_user")?.also { checkText(it) } else cur.nameByUser,
                    areaId = if ("area_id" in msg) msg.str("area_id") else cur.areaId,
                    disabled = if ("disabled_by" in msg) msg.str("disabled_by") != null else cur.disabled,
                    labels = labels,
                )
                reg.upsertDevice(next)
                // A disabled device takes its entities with it.
                if (next.disabled != cur.disabled) reg.entitiesOfDevice(next.id).forEach { e -> if (next.disabled) runtime.states.remove(e.entityId) }
                buildJsonObject { put("id", next.id); put("name_by_user", next.nameByUser); put("area_id", next.areaId); put("disabled_by", if (next.disabled) "user" else null); put("labels", strings(next.labels)) }
            }
            "config/entity_registry/update" -> {
                val entityId = msg.str("entity_id") ?: bad("entity_id is required")
                val cur = reg.entity(entityId) ?: notFound("Entity")
                if ("area_id" in msg) msg.str("area_id")?.let { if (reg.area(it) == null) notFound("Area") }
                val labels = if ("labels" in msg) msg.strings("labels").also(::checkLabels) else cur.labels
                var next = reg.updateEntity(entityId) { e ->
                    e.copy(
                        name = if ("name" in msg) msg.str("name")?.also { checkText(it) } else e.name,
                        icon = if ("icon" in msg) msg.str("icon") else e.icon,
                        areaId = if ("area_id" in msg) msg.str("area_id") else e.areaId,
                        disabled = if ("disabled_by" in msg) msg.str("disabled_by") != null else e.disabled,
                        hidden = if ("hidden_by" in msg) msg.str("hidden_by") != null else e.hidden,
                        labels = labels,
                    )
                } ?: notFound("Entity")
                val newId = msg.str("new_entity_id")
                if (newId != null && newId != entityId) {
                    if (!StateMachine.isValidEntityId(newId) || newId.substringBefore('.') != cur.domain) bad("new_entity_id must be a valid ${cur.domain}.* id")
                    next = reg.renameEntity(entityId, newId) ?: bad("Entity id $newId is already in use")
                    runtime.states[entityId]?.let { old ->
                        runtime.states.remove(entityId)
                        if (!next.disabled) runtime.states.set(newId, old.state, old.attributes)
                    }
                }
                if (next.disabled) runtime.states.remove(next.entityId)
                buildJsonObject {
                    put("entity_id", next.entityId); put("name", next.name); put("icon", next.icon); put("area_id", next.areaId)
                    put("disabled_by", if (next.disabled) "user" else null); put("hidden_by", if (next.hidden) "user" else null); put("labels", strings(next.labels))
                }
            }
            "config/entity_registry/remove" -> {
                val entityId = msg.str("entity_id") ?: bad("entity_id is required")
                reg.entity(entityId) ?: notFound("Entity")
                reg.removeEntity(entityId)
                runtime.states.remove(entityId)
                JsonNull
            }
            "homecore/zones/list" -> JsonArray(presence().allZones().map { it.toJson() })
            "homecore/zones/create", "homecore/zones/update" -> {
                val p = presence()
                val creating = type.endsWith("create")
                val zoneId = if (creating) freeId(name(msg), p.allZones().map { it.id }.toSet()) else id(msg, "zone_id")
                val cur = p.allZones().firstOrNull { it.id == zoneId }
                if (!creating && cur == null) notFound("Zone")
                val zone = Zone(
                    id = zoneId,
                    name = if (creating || "name" in msg) name(msg) else cur!!.name,
                    latitude = if (creating || "latitude" in msg) msg.double("latitude") ?: bad("latitude is required") else cur!!.latitude,
                    longitude = if (creating || "longitude" in msg) msg.double("longitude") ?: bad("longitude is required") else cur!!.longitude,
                    radius = if ("radius" in msg) msg.double("radius") ?: bad("radius must be a number") else cur?.radius ?: 100.0,
                    icon = if ("icon" in msg) msg.str("icon") else cur?.icon,
                    passive = if ("passive" in msg) msg.bool("passive") ?: false else cur?.passive ?: false,
                )
                if (zoneId == "home" && !creating) {
                    // zone.home follows the home location; only its radius is editable here.
                    p.upsertZone(cur!!.copy(radius = zone.radius))
                } else guard { p.upsertZone(zone) }
                p.allZones().first { it.id == zoneId }.toJson()
            }
            "homecore/zones/delete" -> {
                val zoneId = id(msg, "zone_id")
                if (zoneId == "home") bad("zone.home cannot be deleted")
                if (!presence().removeZone(zoneId)) notFound("Zone")
                JsonNull
            }
            "homecore/persons/list" -> JsonArray(presence().persons().map { it.toJson() })
            "homecore/persons/create", "homecore/persons/update" -> {
                val p = presence()
                val creating = type.endsWith("create")
                val pid = if (creating) freeId(name(msg), p.persons().map { it.id }.toSet()) else id(msg, "person_id")
                val cur = p.person(pid)
                if (!creating && cur == null) notFound("Person")
                guard {
                    p.upsertPerson(Person(
                        id = pid,
                        name = if (creating || "name" in msg) name(msg) else cur!!.name,
                        userId = if ("user_id" in msg) msg.str("user_id") else cur?.userId,
                        deviceTrackers = if ("device_trackers" in msg) msg.strings("device_trackers") else cur?.deviceTrackers.orEmpty(),
                    )).toJson()
                }
            }
            "homecore/persons/delete" -> { if (!presence().removePerson(id(msg, "person_id"))) notFound("Person"); JsonNull }
            else -> null
        }
    }

    private fun presence(): PresenceSystem = presence ?: throw SystemApiException("not_supported", "Presence is not available on this hub")

    private inline fun <T> guard(block: () -> T): T = try { block() } catch (e: IllegalArgumentException) { throw SystemApiException("invalid_format", e.message ?: "Invalid request") }

    private fun checkLabels(ids: List<String>) {
        if (ids.size > 50) bad("At most 50 labels")
        ids.forEach { if (reg.label(it) == null) notFound("Label $it") }
    }

    private fun checkText(s: String) { if (s.length > 128) bad("Text is too long") }

    private fun strings(l: List<String>) = JsonArray(l.map(::JsonPrimitive))

    companion object {
        val WRITES = setOf(
            "config/floor_registry/create", "config/floor_registry/update", "config/floor_registry/delete",
            "config/label_registry/create", "config/label_registry/update", "config/label_registry/delete",
            "config/area_registry/create", "config/area_registry/update", "config/area_registry/delete",
            "config/device_registry/update", "config/entity_registry/update", "config/entity_registry/remove",
            "homecore/zones/create", "homecore/zones/update", "homecore/zones/delete",
            "homecore/persons/create", "homecore/persons/update", "homecore/persons/delete",
        )
        val COMMANDS = WRITES + setOf(
            "config/floor_registry/list", "config/label_registry/list", "config/area_registry/list", "config/device_registry/list", "config/entity_registry/list", "homecore/zones/list", "homecore/persons/list",
        )

        private fun bad(message: String): Nothing = throw SystemApiException("invalid_format", message)
        private fun notFound(what: String): Nothing = throw SystemApiException("not_found", "$what not found")
        private fun id(msg: JsonObject, key: String) = msg.str(key) ?: bad("$key is required")
        private fun name(msg: JsonObject): String = msg.str("name")?.trim()?.takeIf { it.isNotEmpty() && it.length <= 64 } ?: bad("name is required (at most 64 characters)")

        private fun freeId(name: String, taken: Set<String>): String {
            val base = slugify(name).ifEmpty { "item" }.take(40)
            var id = base
            var n = 2
            while (id in taken) id = "${base}_${n++}"
            return id
        }

        private fun JsonObject.str(k: String): String? = (this[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
        private fun JsonObject.int(k: String): Int? = (this[k] as? JsonPrimitive)?.intOrNull
        private fun JsonObject.double(k: String): Double? = (this[k] as? JsonPrimitive)?.doubleOrNull
        private fun JsonObject.bool(k: String): Boolean? = (this[k] as? JsonPrimitive)?.booleanOrNull
        private fun JsonObject.strings(k: String): List<String> = when (val v = this[k]) {
            null, JsonNull -> emptyList()
            is JsonArray -> v.map { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content ?: bad("$k must be a list of strings") }.also { if (it.size > 100) bad("$k is too long") }
            else -> bad("$k must be a list of strings")
        }

        private fun Floor.toJson() = buildJsonObject { put("floor_id", id); put("name", name); put("level", level); put("icon", icon) }
        private fun Label.toJson() = buildJsonObject { put("label_id", id); put("name", name); put("color", color); put("icon", icon); put("description", description) }
        private fun Area.toJson() = buildJsonObject {
            put("area_id", id); put("name", name); put("floor_id", floorId); put("icon", icon)
            put("aliases", JsonArray(aliases.map(::JsonPrimitive)))
        }
    }
}

/**
 * Keeps disabled entities out of the state machine: a state that appears for an entity the user disabled in the registry
 * (its integration still reports it) is removed again, so automations, dashboards and the logbook never see it.
 */
class DisabledEntityGuard(private val runtime: EntityRuntime) {
    fun start(scope: CoroutineScope) {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            runtime.states.changes.collect { ch ->
                if (ch.newState == null) return@collect
                val entry = runtime.registries.entity(ch.entityId) ?: return@collect
                val deviceOff = entry.deviceId?.let { runtime.registries.device(it)?.disabled } == true
                if (entry.disabled || deviceOff) runtime.states.remove(ch.entityId)
            }
        }
    }
}
