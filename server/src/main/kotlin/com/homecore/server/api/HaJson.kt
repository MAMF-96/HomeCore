package com.homecore.server.api

import com.homecore.smarthome.entity.Context
import com.homecore.smarthome.entity.EntityState
import com.homecore.smarthome.entity.Event
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** JSON used on the wire. Null fields are sent explicitly, as Home Assistant does. */
val HomeCoreJson: Json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = true
}

/** A state in Home Assistant shape, with credentials redacted. */
fun EntityState.toHaJson(): JsonObject =
    Redaction.element(HomeCoreJson.encodeToJsonElement(EntityState.serializer(), this)) as JsonObject

fun Context.toHaJson(): JsonObject = buildJsonObject {
    put("id", id)
    put("user_id", userId)
    put("parent_id", parentId)
}

/** A bus event in Home Assistant `event` shape (`event_type`, `data`, `origin`, `time_fired`, `context`). */
fun Event.toHaJson(): JsonObject = buildJsonObject {
    put("event_type", type)
    put("data", Redaction.element(data))
    put("origin", "LOCAL")
    put("time_fired", timeFired.toString())
    put("context", context.toHaJson())
}

/** `{ domain: { service: {} } }`, the shape of `get_services`. */
fun servicesJson(services: Map<String, Set<String>>): JsonObject = buildJsonObject {
    for (domain in services.keys.sorted()) {
        put(domain, buildJsonObject {
            for (service in services.getValue(domain).sorted()) put(service, JsonObject(emptyMap()))
        })
    }
}

fun List<EntityState>.toHaJsonArray(): JsonArray = JsonArray(map { it.toHaJson() })

/** Message builders for the WebSocket protocol (`result`, `event`, `pong`, auth replies). */
object WsMessages {
    fun result(id: Long?, value: JsonElement? = null): JsonObject = buildJsonObject {
        put("id", id)
        put("type", "result")
        put("success", true)
        put("result", value ?: JsonNull)
    }

    fun error(id: Long?, code: String, message: String): JsonObject = buildJsonObject {
        put("id", id)
        put("type", "result")
        put("success", false)
        put("error", buildJsonObject {
            put("code", code)
            put("message", Redaction.string(message))
        })
    }

    fun event(subscription: Long, event: Event): JsonObject = buildJsonObject {
        put("id", subscription)
        put("type", "event")
        put("event", event.toHaJson())
    }

    fun pong(id: Long): JsonObject = buildJsonObject {
        put("id", id)
        put("type", "pong")
    }

    fun authRequired(version: String): JsonObject = buildJsonObject {
        put("type", "auth_required")
        put("ha_version", version)
    }

    fun authOk(version: String): JsonObject = buildJsonObject {
        put("type", "auth_ok")
        put("ha_version", version)
    }

    fun authInvalid(message: String): JsonObject = buildJsonObject {
        put("type", "auth_invalid")
        put("message", message)
    }
}
