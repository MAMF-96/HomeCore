package com.homecore.smarthome.entity

import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import kotlinx.serialization.SerialName
import kotlinx.serialization.Transient
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlin.random.Random

/**
 * Who / what caused a change (Home Assistant `Context`). Service calls create one; the state changes they
 * cause carry it, so a trace can follow `call_service` → `state_changed`.
 */
@Serializable
data class Context(
    val id: String = newContextId(),
    @SerialName("user_id") val userId: String? = null,
    @SerialName("parent_id") val parentId: String? = null,
    /**
     * Set by the API layer for a call made by a signed-in user: whether that user is an admin. Null for internal calls
     * (automations, scripts, the local hub), which are trusted. Never serialised.
     */
    @Transient val isAdmin: Boolean? = null,
    /** The transport the call came in on (`ws`, `rest`), used to scope rate limits and lockouts. Never serialised. */
    @Transient val source: String? = null,
)

private const val CROCKFORD = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"

/** 26-char Crockford base32 id (ULID-shaped, random). */
fun newContextId(random: Random = Random.Default): String =
    buildString(26) { repeat(26) { append(CROCKFORD[random.nextInt(CROCKFORD.length)]) } }

/**
 * The state of one entity, as in Home Assistant: [state] is a short string (`on`, `off`, `21.5`, `cool`,
 * `unavailable`…), [attributes] carry the rest. [lastChanged] moves only when [state] changes; [lastUpdated]
 * also moves on attribute changes.
 */
@Serializable
data class EntityState(
    @SerialName("entity_id") val entityId: String,
    val state: String,
    val attributes: JsonObject = JsonObject(emptyMap()),
    @SerialName("last_changed") val lastChanged: Instant,
    @SerialName("last_updated") val lastUpdated: Instant,
    val context: Context = Context(),
) {
    val domain: String get() = entityId.substringBefore('.')
    val objectId: String get() = entityId.substringAfter('.')
}

/** A room / zone of the home. */
@Serializable
data class Area(
    val id: String,
    val name: String,
    val floorId: String? = null,
    val icon: String? = null,
    val aliases: List<String> = emptyList(),
)

/** A floor of the home; areas point at it with `floorId`. */
@Serializable
data class Floor(
    val id: String,
    val name: String,
    val level: Int? = null,
    val icon: String? = null,
)

/** A label: a free tag for entities, devices and areas. */
@Serializable
data class Label(
    val id: String,
    val name: String,
    val color: String? = null,
    val icon: String? = null,
    val description: String? = null,
)

/** A physical (or logical) device that owns one or more entities. */
@Serializable
data class DeviceEntry(
    val id: String,
    /** Integration (config entry) that provides it. */
    val integrationId: String? = null,
    val name: String,
    val nameAr: String? = null,
    val nameByUser: String? = null,
    val manufacturer: String? = null,
    val model: String? = null,
    val swVersion: String? = null,
    val areaId: String? = null,
    /** Free-form area reported by the device's backend (HA `suggested_area`). */
    val suggestedArea: String? = null,
    /** Transport the device is reached over (`MQTT`, `WIFI`, `LAN`, `MATTER`). */
    val protocol: String? = null,
    /** IP / host / URL of the device. */
    val address: String? = null,
    /** HomeCore legacy device kind (`SWITCH`, `LIGHT`, `AC`, `SENSOR`, `CAMERA`), used to project back to `SmartDevice`. */
    val legacyType: String? = null,
    val disabled: Boolean = false,
    val labels: List<String> = emptyList(),
)

/** Registry record of an entity: a stable [uniqueId] mapped to a user-visible [entityId]. */
@Serializable
data class EntityEntry(
    val entityId: String,
    val uniqueId: String,
    /** Integration platform / config entry id that provides it. */
    val platform: String,
    val deviceId: String? = null,
    /** Overrides the device's area. */
    val areaId: String? = null,
    val name: String? = null,
    val originalName: String? = null,
    /** Role of the entity on its device (`main`, `temperature`, `humidity`, `battery`, `power`). */
    val translationKey: String? = null,
    val deviceClass: String? = null,
    val unitOfMeasurement: String? = null,
    val icon: String? = null,
    val disabled: Boolean = false,
    val hidden: Boolean = false,
    val labels: List<String> = emptyList(),
) {
    val domain: String get() = entityId.substringBefore('.')
}

/** An event on the [EventBus] (`state_changed`, `call_service`, `homecore_started`, …). */
data class Event(
    val type: String,
    val data: JsonObject = JsonObject(emptyMap()),
    val timeFired: Instant,
    val context: Context = Context(),
)

object EventTypes {
    const val STATE_CHANGED = "state_changed"
    const val CALL_SERVICE = "call_service"
    const val HOMECORE_STARTED = "homecore_started"
    const val AUTOMATION_TRIGGERED = "automation_triggered"
    const val SCRIPT_STARTED = "script_started"
    const val WEBHOOK = "webhook"
    const val REGISTRY_UPDATED = "registry_updated"
}

/** Well-known states. */
object States {
    const val ON = "on"
    const val OFF = "off"
    const val UNAVAILABLE = "unavailable"
    const val UNKNOWN = "unknown"
    const val IDLE = "idle"
    const val STREAMING = "streaming"
}

/** Source of "now" for the entity layer; tests pass a fake. */
fun interface TimeSource {
    fun now(): Instant

    companion object {
        val System: TimeSource = TimeSource { Clock.System.now() }
    }
}
