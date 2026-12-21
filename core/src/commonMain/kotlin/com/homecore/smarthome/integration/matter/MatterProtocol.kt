package com.homecore.smarthome.integration.matter

import com.homecore.smarthome.integration.bool
import com.homecore.smarthome.integration.int
import com.homecore.smarthome.integration.obj
import com.homecore.smarthome.integration.str
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put

class MatterException(message: String) : Exception(message)

/** A commissioned Matter node: its attributes keyed `"<endpoint>/<cluster>/<attribute>"` (decimal ids, as python-matter-server sends them). */
class MatterNode(val nodeId: Int, var available: Boolean, val attributes: MutableMap<String, JsonElement>) {
    fun attr(endpoint: Int, cluster: Int, attribute: Int): JsonElement? = attributes["$endpoint/$cluster/$attribute"]

    fun number(endpoint: Int, cluster: Int, attribute: Int): Double? = (attr(endpoint, cluster, attribute) as? JsonPrimitive)?.let { p ->
        p.doubleOrNull ?: if (p.content == "true" || p.content == "false") (if (p.content == "true") 1.0 else 0.0) else null
    }

    fun flag(endpoint: Int, cluster: Int, attribute: Int): Boolean? = (attr(endpoint, cluster, attribute) as? JsonPrimitive)?.let { p ->
        p.content.let { if (it == "true") true else if (it == "false") false else p.doubleOrNull?.let { d -> d != 0.0 } }
    }

    fun hasCluster(endpoint: Int, cluster: Int): Boolean = attributes.keys.any { it.startsWith("$endpoint/$cluster/") }

    fun endpoints(): Set<Int> = attributes.keys.mapNotNull { it.substringBefore('/').toIntOrNull() }.toSet()
}

/**
 * The python-matter-server WebSocket protocol (`ws://host:5580/ws`): server info, `message_id` requests and answers, and
 * `attribute_updated` / `node_added` / `node_updated` / `node_removed` events. Pure functions over JSON.
 */
object MatterProtocol {
    /** Schema version this client was written against; a server whose minimum is higher is refused. */
    const val CLIENT_SCHEMA = 11

    // Cluster and attribute ids used by the entity mapping (Matter core spec).
    const val CLUSTER_BASIC = 40
    const val CLUSTER_POWER_SOURCE = 47
    const val CLUSTER_BOOLEAN_STATE = 69
    const val CLUSTER_ON_OFF = 6
    const val CLUSTER_LEVEL = 8
    const val CLUSTER_DOOR_LOCK = 257
    const val CLUSTER_WINDOW_COVERING = 258
    const val CLUSTER_THERMOSTAT = 513
    const val CLUSTER_COLOR = 768
    const val CLUSTER_TEMPERATURE = 1026
    const val CLUSTER_HUMIDITY = 1029
    const val CLUSTER_OCCUPANCY = 1030

    const val ATTR_ON_OFF = 0
    const val ATTR_LEVEL_CURRENT = 0
    const val ATTR_COLOR_MIREDS = 7
    const val ATTR_COLOR_MODE = 8
    const val ATTR_LOCK_STATE = 0
    const val ATTR_COVER_LIFT_100THS = 14
    const val ATTR_THERMOSTAT_LOCAL_TEMP = 0
    const val ATTR_THERMOSTAT_COOL_SETPOINT = 17
    const val ATTR_THERMOSTAT_HEAT_SETPOINT = 18
    const val ATTR_THERMOSTAT_SYSTEM_MODE = 28
    const val ATTR_MEASURED_VALUE = 0
    const val ATTR_OCCUPANCY = 0
    const val ATTR_STATE_VALUE = 0
    const val ATTR_BATTERY_HALF_PERCENT = 12
    const val ATTR_NODE_LABEL = 5
    const val ATTR_PRODUCT_NAME = 3
    const val ATTR_VENDOR_NAME = 1
    const val ATTR_SOFTWARE_VERSION = 10

    /** `SystemMode` values (Thermostat cluster) → HA hvac modes. */
    val SYSTEM_MODES: Map<Int, String> = mapOf(0 to "off", 1 to "heat_cool", 3 to "cool", 4 to "heat")

    /** Door lock `LockState`: 1 locked, 2 unlocked, 3 unlatched, 0 not fully locked. */
    fun lockState(v: Int?): String = when (v) { 1 -> "locked"; 2, 3 -> "unlocked"; else -> "unknown" }

    fun parse(text: String): JsonObject =
        (runCatching { Json.parseToJsonElement(text) }.getOrNull() as? JsonObject) ?: throw MatterException("Not a JSON object")

    /** The server's first message: refused when its minimum schema is newer than [CLIENT_SCHEMA]. */
    fun checkServerInfo(msg: JsonObject): Int {
        val info = msg.obj("server_info") ?: msg
        val schema = info.int("schema_version") ?: throw MatterException("No schema_version in the server info")
        val min = info.int("min_supported_schema_version") ?: 1
        if (min > CLIENT_SCHEMA) throw MatterException("python-matter-server needs schema $min or newer; HomeCore supports up to $CLIENT_SCHEMA")
        return schema
    }

    fun request(messageId: String, command: String, args: Map<String, JsonElement> = emptyMap()): String {
        val msg = LinkedHashMap<String, JsonElement>()
        msg["message_id"] = JsonPrimitive(messageId)
        msg["command"] = JsonPrimitive(command)
        if (args.isNotEmpty()) msg["args"] = JsonObject(args)
        return JsonObject(msg).toString()
    }

    fun nodeArgs(nodeId: Int): Map<String, JsonElement> = mapOf("node_id" to JsonPrimitive(nodeId))

    /** `device_command` arguments: a cluster command on an endpoint, e.g. `On` on OnOff. */
    fun deviceCommand(
        nodeId: Int,
        endpoint: Int,
        cluster: Int,
        command: String,
        payload: JsonObject = JsonObject(emptyMap()),
        timedRequestTimeoutMs: Int? = null,
    ): Map<String, JsonElement> = buildMap {
        put("node_id", JsonPrimitive(nodeId))
        put("endpoint_id", JsonPrimitive(endpoint))
        put("cluster_id", JsonPrimitive(cluster))
        put("command_name", JsonPrimitive(command))
        put("payload", payload)
        // Door Lock commands are timed invokes: the server opens the timed interaction for this many milliseconds.
        if (timedRequestTimeoutMs != null) put("timed_request_timeout_ms", JsonPrimitive(timedRequestTimeoutMs))
    }

    fun writeAttribute(nodeId: Int, endpoint: Int, cluster: Int, attribute: Int, value: JsonElement): Map<String, JsonElement> = mapOf(
        "node_id" to JsonPrimitive(nodeId),
        "attribute_path" to JsonPrimitive("$endpoint/$cluster/$attribute"),
        "value" to value,
    )

    fun nodes(list: JsonArray): List<MatterNode> = list.mapNotNull { (it as? JsonObject)?.let(::node) }

    fun node(o: JsonObject): MatterNode? {
        val id = o.int("node_id") ?: return null
        val attrs = LinkedHashMap<String, JsonElement>()
        (o["attributes"] as? JsonObject)?.forEach { (k, v) -> attrs[k] = v }
        return MatterNode(id, o.bool("available") ?: true, attrs)
    }

    /** Answers: `result` on success, or `error_code` + `details`. */
    class Answer(val messageId: String?, val result: JsonElement?, val error: String?)

    fun answer(msg: JsonObject): Answer {
        val error = if (msg.containsKey("error_code")) (msg.str("details") ?: "error ${msg.str("error_code")}") else null
        return Answer(msg.str("message_id"), msg["result"], error)
    }

    /** A pushed event: `event` name and `data`. */
    class Event(val name: String, val data: JsonElement?)

    fun event(msg: JsonObject): Event? = msg.str("event")?.let { Event(it, msg["data"]) }

    /** `attribute_updated` data: `[node_id, "endpoint/cluster/attribute", value]`. */
    fun attributeUpdate(data: JsonElement?): Triple<Int, String, JsonElement>? {
        val a = data as? JsonArray ?: return null
        if (a.size != 3) return null
        val node = (a[0] as? JsonPrimitive)?.content?.toIntOrNull() ?: return null
        val path = (a[1] as? JsonPrimitive)?.content ?: return null
        return Triple(node, path, a[2])
    }
}
