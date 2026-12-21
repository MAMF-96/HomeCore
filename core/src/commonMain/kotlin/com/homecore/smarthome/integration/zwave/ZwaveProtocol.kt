package com.homecore.smarthome.integration.zwave

import com.homecore.smarthome.integration.arr
import com.homecore.smarthome.integration.bool
import com.homecore.smarthome.integration.int
import com.homecore.smarthome.integration.obj
import com.homecore.smarthome.integration.prim
import com.homecore.smarthome.integration.str
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class ZwaveException(message: String) : Exception(message)

/**
 * The zwave-js-server WebSocket protocol (https://zwave-js.github.io/zwave-js-server): the version handshake and schema
 * negotiation, request / response / event messages, the node and value model, and the command builders used here.
 * Pure functions over JSON, so the wire format is tested on recorded messages.
 */
object ZwaveProtocol {
    /** Highest schema version this client was written against; the negotiated one is the lower of this and the server's max. */
    const val CLIENT_MAX_SCHEMA = 40

    /** `start_listening` value property that carries a node's battery level. */
    const val CC_BINARY_SENSOR = 48
    const val CC_MULTILEVEL_SENSOR = 49
    const val CC_METER = 50
    const val CC_COLOR_SWITCH = 51
    const val CC_THERMOSTAT_MODE = 64
    const val CC_THERMOSTAT_SETPOINT = 67
    const val CC_BINARY_SWITCH = 37
    const val CC_MULTILEVEL_SWITCH = 38
    const val CC_DOOR_LOCK = 98
    const val CC_BATTERY = 128

    /** Door lock values (Door Lock CC `targetMode` / `currentMode`). */
    const val LOCK_SECURED = 255
    const val LOCK_UNSECURED = 0

    /** Thermostat `mode` values. */
    val HVAC_MODES: Map<Int, String> = mapOf(0 to "off", 1 to "heat", 2 to "cool", 3 to "heat_cool")

    /** `ColorComponent` keys of Color Switch values. */
    const val COLOR_WARM_WHITE = 0
    const val COLOR_RED = 2
    const val COLOR_GREEN = 3
    const val COLOR_BLUE = 4

    class Version(val minSchema: Int, val maxSchema: Int, val driverVersion: String?)

    fun parse(text: String): JsonObject =
        (runCatching { Json.parseToJsonElement(text) }.getOrNull() as? JsonObject) ?: throw ZwaveException("Not a JSON object")

    fun parseVersion(text: String): Version {
        val m = parse(text)
        if (m.str("type") != "version") throw ZwaveException("Expected a version message from zwave-js-server")
        val min = m.int("minSchemaVersion") ?: throw ZwaveException("No schema range in the version message")
        val max = m.int("maxSchemaVersion") ?: throw ZwaveException("No schema range in the version message")
        return Version(min, max, m.str("driverVersion"))
    }

    /** The schema version to send in `initialize`; refuses a server whose schema range does not overlap ours. */
    fun negotiate(v: Version): Int {
        val chosen = minOf(v.maxSchema, CLIENT_MAX_SCHEMA)
        if (chosen < v.minSchema) throw ZwaveException("zwave-js-server schema ${v.minSchema}..${v.maxSchema} is too new for HomeCore (max $CLIENT_MAX_SCHEMA)")
        return chosen
    }

    fun command(id: String, command: String, fields: Map<String, JsonElement> = emptyMap()): String =
        JsonObject(mapOf("messageId" to JsonPrimitive(id), "command" to JsonPrimitive(command)) + fields).toString()

    fun initializeFields(schema: Int): Map<String, JsonElement> = mapOf(
        "schemaVersion" to JsonPrimitive(schema),
        "additionalUserAgentComponents" to buildJsonObject { put("HomeCore", "0.1") },
    )

    fun setValueFields(nodeId: Int, valueId: JsonObject, value: JsonElement): Map<String, JsonElement> =
        mapOf("nodeId" to JsonPrimitive(nodeId), "valueId" to valueId, "value" to value)

    fun nodeFields(nodeId: Int): Map<String, JsonElement> = mapOf("nodeId" to JsonPrimitive(nodeId))

    /** `controller.begin_inclusion` / `begin_exclusion` options: the default strategy. */
    fun inclusionFields(): Map<String, JsonElement> = mapOf("options" to buildJsonObject { put("strategy", 0) })

    /** The `inclusionGrant` answering a `grant security classes` request: every requested class, no client-side auth. */
    fun inclusionGrant(requested: JsonObject): JsonObject = buildJsonObject {
        put("securityClasses", JsonArray((requested.arr("securityClasses") ?: JsonArray(emptyList())).filter { (it as? JsonPrimitive)?.content?.toIntOrNull() != null }))
        put("clientSideAuth", false)
    }

    /** Nodes of a `start_listening` result (`result.state`). */
    fun nodes(state: JsonObject): List<ZwaveNode> =
        (state.arr("nodes") ?: JsonArray(emptyList())).mapNotNull { (it as? JsonObject)?.let(::parseNode) }

    private fun parseNode(n: JsonObject): ZwaveNode? {
        val id = n.int("nodeId") ?: return null
        val raw = n["values"]
        val list: List<JsonObject> = when (raw) {
            is JsonArray -> raw.mapNotNull { it as? JsonObject }
            is JsonObject -> raw.values.mapNotNull { it as? JsonObject }
            else -> emptyList()
        }
        val values = LinkedHashMap<String, ZwaveValue>()
        for (v in list) parseValue(v)?.let { values[it.id.key] = it }
        val config = n.obj("deviceConfig")
        return ZwaveNode(
            nodeId = id,
            status = status(n["status"]),
            name = n.str("name")?.takeIf { it.isNotBlank() } ?: config?.str("label")?.takeIf { it.isNotBlank() },
            manufacturer = config?.str("manufacturer") ?: n.str("manufacturer"),
            model = n.str("productLabel") ?: config?.str("description") ?: config?.str("label"),
            firmware = n.str("firmwareVersion"),
            values = values,
        )
    }

    private fun parseValue(v: JsonObject): ZwaveValue? {
        val id = valueIdOf(v) ?: return null
        val meta = v.obj("metadata")
        return ZwaveValue(
            id = id,
            type = meta.str("type"),
            unit = meta.str("unit"),
            label = meta.str("label") ?: v.str("propertyName"),
            readable = meta.bool("readable") ?: true,
            writeable = meta.bool("writeable") ?: false,
            value = v["value"],
        )
    }

    /** The value id of a node value dump or event argument (`commandClass`, `endpoint`, `property`, `propertyKey`). */
    fun valueIdOf(v: JsonObject): ZwaveValueId? {
        val cc = v.int("commandClass") ?: return null
        val property = v.prim("property") ?: return null
        return ZwaveValueId(cc, v.int("endpoint") ?: 0, property, v.prim("propertyKey"))
    }

    private fun status(e: JsonElement?): String {
        val p = e as? JsonPrimitive ?: return "unknown"
        p.content.toIntOrNull()?.let { return STATUS.getOrElse(it) { "unknown" } }
        return p.content.lowercase().takeIf { it in STATUS } ?: "unknown"
    }

    private val STATUS = listOf("alive", "asleep", "awake", "dead", "unknown")

    /** An event message, flat (`{"type":"event","event":"…"}`) or nested under `event` as zwave-js-server sends it now. */
    data class Event(val name: String, val source: String?, val nodeId: Int?, val args: JsonObject)

    fun event(msg: JsonObject): Event {
        val body = msg.obj("event") ?: msg
        val args = body.obj("args") ?: body
        return Event(
            name = body.str("event").orEmpty(),
            source = body.str("source"),
            nodeId = body.int("nodeId") ?: args.int("nodeId"),
            args = args,
        )
    }

    /** `value updated` arguments: which value changed and to what. */
    fun valueUpdate(e: Event): Pair<ZwaveValueId, JsonElement?>? {
        val id = valueIdOf(e.args) ?: return null
        return id to e.args["newValue"]
    }

    /** Events that change which nodes / values exist (a full `start_listening` resynchronises). */
    val STRUCTURE_EVENTS = setOf("node added", "node removed", "value added", "value removed", "node ready", "driver ready")
}

/** Identifies a node value: command class, endpoint, property and optional property key (text comparison, like zwave-js). */
data class ZwaveValueId(val commandClass: Int, val endpoint: Int, val property: JsonPrimitive, val propertyKey: JsonPrimitive?) {
    val key: String get() = "$commandClass/$endpoint/${property.content}/${propertyKey?.content.orEmpty()}"

    fun toJson(): JsonObject = buildJsonObject {
        put("commandClass", commandClass)
        put("endpoint", endpoint)
        put("property", property)
        propertyKey?.let { put("propertyKey", it) }
    }

    companion object {
        fun of(commandClass: Int, endpoint: Int, property: String, propertyKey: String? = null) =
            ZwaveValueId(commandClass, endpoint, JsonPrimitive(property), propertyKey?.let { JsonPrimitive(it) })
    }
}

class ZwaveValue(
    val id: ZwaveValueId,
    val type: String?,
    val unit: String?,
    val label: String?,
    val readable: Boolean,
    val writeable: Boolean,
    var value: JsonElement?,
)

class ZwaveNode(
    val nodeId: Int,
    var status: String,
    val name: String?,
    val manufacturer: String?,
    val model: String?,
    val firmware: String?,
    val values: MutableMap<String, ZwaveValue>,
) {
    val isDead: Boolean get() = status == "dead"

    fun value(commandClass: Int, endpoint: Int, property: String, propertyKey: String? = null): ZwaveValue? =
        values[ZwaveValueId.of(commandClass, endpoint, property, propertyKey).key]

    fun valuesOf(commandClass: Int, endpoint: Int): List<ZwaveValue> =
        values.values.filter { it.id.commandClass == commandClass && it.id.endpoint == endpoint }

    /** A writable value of [target] (the target property), else of [current] when that one is writable too. */
    fun target(commandClass: Int, endpoint: Int, target: String, current: String, propertyKey: String? = null): ZwaveValue? =
        value(commandClass, endpoint, target, propertyKey)?.takeIf { it.writeable }
            ?: value(commandClass, endpoint, current, propertyKey)?.takeIf { it.writeable }
}
