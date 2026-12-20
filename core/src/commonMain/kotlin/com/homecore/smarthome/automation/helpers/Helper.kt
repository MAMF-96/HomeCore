package com.homecore.smarthome.automation.helpers

import com.homecore.smarthome.automation.AutomationEnv
import com.homecore.smarthome.automation.ConfigException
import kotlinx.coroutines.CoroutineScope
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put

/**
 * One helper entity (input_boolean, counter, timer, template sensor…). [config] is the stored item (with `id`).
 * Helpers that keep a value across restarts return it from [restoreData] and get it back in [start].
 */
abstract class Helper(protected val env: AutomationEnv, val id: String, val config: JsonObject) {
    abstract val entityDomain: String
    open val entityId: String get() = "$entityDomain.$id"
    val name: String get() = config.string("name") ?: id

    /** Set by the manager: call after a change that [restoreData] should persist. */
    var onChanged: () -> Unit = {}

    open fun start(scope: CoroutineScope, restored: JsonObject?) {}
    open fun stop() {}

    /** Handles `<domain>.<service>` for this entity. */
    open suspend fun service(service: String, data: JsonObject): Unit = throw ConfigException("$entityDomain.$service is not supported by $entityId")

    open fun restoreData(): JsonObject? = null

    protected fun publish(state: String, attrs: JsonObjectBuilder.() -> Unit = {}) {
        env.states.set(entityId, state, buildJsonObject {
            attrs()
            config.string("icon")?.let { put("icon", it) }
            put("friendly_name", name)
        })
    }
}

/** How one helper type is configured, validated and created. */
class HelperType(
    /** Name used in storage and the WebSocket API (`input_boolean`, `utility_meter`…). */
    val type: String,
    /** Domain of the entity it creates (`sensor` for `utility_meter`…). */
    val entityDomain: (JsonObject) -> String,
    /** Services: domain → names, dispatched to the targeted helper entities. */
    val services: Map<String, Set<String>>,
    /** Validates a create/update payload and fills defaults; throws [ConfigException]. */
    val normalize: (JsonObject) -> JsonObject,
    val create: (AutomationEnv, String, JsonObject) -> Helper,
)

// ---------------------------------------------------------------------------------------------- config access

internal fun JsonObject.string(k: String): String? = (this[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
internal fun JsonObject.number(k: String): Double? = (this[k] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.let { it.doubleOrNull ?: it.content.toDoubleOrNull() }
internal fun JsonObject.flag(k: String): Boolean? = (this[k] as? JsonPrimitive)?.booleanOrNull
internal fun JsonObject.stringList(k: String): List<String>? = (this[k] as? JsonArray)?.map { (it as? JsonPrimitive)?.content ?: throw ConfigException("$k must be a list of strings") }

internal fun JsonObject.with(vararg pairs: Pair<String, JsonElement?>): JsonObject =
    JsonObject(this + pairs.filter { it.second != null && it.first !in this }.associate { it.first to it.second!! })

internal fun requireName(o: JsonObject) {
    val n = o.string("name") ?: throw ConfigException("name is required")
    if (n.isBlank() || n.length > 100) throw ConfigException("name must be 1-100 characters")
}

internal fun dataNumber(data: JsonObject, k: String): Double =
    data.number(k) ?: throw ConfigException("$k is required (a number)")

internal fun dataString(data: JsonObject, k: String): String =
    (data[k] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content ?: throw ConfigException("$k is required")
