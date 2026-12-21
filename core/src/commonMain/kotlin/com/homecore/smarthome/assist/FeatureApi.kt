package com.homecore.smarthome.assist

import com.homecore.smarthome.automation.ConfigException
import com.homecore.smarthome.domains.DeviceDomains
import com.homecore.smarthome.entity.EntityRuntime
import com.homecore.smarthome.system.Caller
import com.homecore.smarthome.system.SystemApiException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * Phase 5 commands shared by the server (WebSocket) and the app's embedded hub: Assist (`conversation/process`,
 * settings, exposure, automation drafting, timers), to-do lists and the hub-held device entities (incl. alarm codes).
 * [handle] returns null for a command that is not one of [COMMANDS].
 */
class FeatureApi(
    private val runtime: EntityRuntime,
    private val assist: AssistSystem,
    private val domains: DeviceDomains,
) {
    suspend fun handle(type: String, m: JsonObject, caller: Caller, mayCall: (String, String) -> Boolean = { _, _ -> true }): JsonElement? {
        if (type !in COMMANDS) return null
        if (type in ADMIN && !caller.isAdmin) throw SystemApiException("unauthorized", "Admin access required")
        return try {
            when (type) {
                "conversation/process" -> {
                    val text = m.s("text") ?: throw SystemApiException("invalid_format", "text is required")
                    if (text.length > 1000) throw SystemApiException("invalid_format", "text is too long")
                    assist.agent.process(text, m.s("language"), m.s("conversation_id"), AssistCaller(caller.userId, caller.isAdmin, mayCall)).toJson()
                }
                "conversation/agent/info" -> buildJsonObject { putJsonArray("languages") { add(JsonPrimitive("en")); add(JsonPrimitive("ar")) }; put("name", "HomeCore") }
                "assist/settings/get" -> buildJsonObject {
                    put("settings", assist.settingsJson())
                    put("stt_available", assist.stt != null); put("tts_available", assist.tts != null)
                }
                "assist/settings/set" -> {
                    val patch = m["settings"] as? JsonObject ?: throw SystemApiException("invalid_format", "settings is required")
                    assist.saveSettings(assist.parseSettings(JsonObject(assist.settingsJson() + patch)))
                    assist.settingsJson()
                }
                "assist/expose/list" -> {
                    val s = assist.settings.value
                    JsonArray(runtime.states.states.value.values.sortedBy { it.entityId }.map { st ->
                        buildJsonObject {
                            put("entity_id", st.entityId)
                            put("name", (st.attributes["friendly_name"] as? JsonPrimitive)?.content ?: st.entityId)
                            put("exposed", Exposure.isExposed(st, s))
                            put("needs_confirmation", Exposure.needsConfirmation(st, s))
                            putJsonArray("aliases") { s.aliases[st.entityId].orEmpty().forEach { add(JsonPrimitive(it)) } }
                        }
                    })
                }
                "assist/expose/set" -> {
                    val ids = (m["entity_ids"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content } ?: throw SystemApiException("invalid_format", "entity_ids is required")
                    val exposed = (m["exposed"] as? JsonPrimitive)?.booleanOrNull ?: throw SystemApiException("invalid_format", "exposed is required")
                    if (ids.size > 500) throw SystemApiException("invalid_format", "Too many entities")
                    val cur = assist.settings.value
                    assist.saveSettings(cur.copy(exposed = cur.exposed + ids.associateWith { exposed }))
                    JsonNull
                }
                "assist/aliases/set" -> {
                    val id = m.s("entity_id") ?: throw SystemApiException("invalid_format", "entity_id is required")
                    val list = (m["aliases"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content?.trim()?.takeIf { a -> a.isNotEmpty() } }.orEmpty()
                    val cur = assist.settings.value
                    assist.saveSettings(cur.copy(aliases = if (list.isEmpty()) cur.aliases - id else cur.aliases + (id to list)))
                    JsonNull
                }
                "homecore/assist/draft_automation" -> {
                    val text = m.s("text") ?: throw SystemApiException("invalid_format", "text is required")
                    if (text.length > 500) throw SystemApiException("invalid_format", "text is too long")
                    val d = AutomationDrafter(assist.agent.matcher()).draft(text)
                    buildJsonObject { put("automation", d.config); putJsonArray("problems") { d.problems.forEach { add(JsonPrimitive(it)) } } }
                }
                "homecore/assist/timers" -> JsonArray(assist.timers.timers.value.values.map { t ->
                    buildJsonObject { put("id", t.id); put("name", t.name); put("seconds", t.duration.inWholeSeconds); put("ends_at", t.endsAt.toString()) }
                })
                "todo/item/list" -> buildJsonObject { put("items", assist.todo.itemsJson(entity(m))) }
                "todo/item/move" -> {
                    if (!mayCall("todo", "update_item")) throw SystemApiException("unauthorized", "Not allowed")
                    assist.todo.move(entity(m), m.s("uid") ?: throw SystemApiException("invalid_format", "uid is required"), m.s("previous_uid")); JsonNull
                }
                "homecore/todo/lists" -> JsonArray(assist.todo.lists.value.values.map { l ->
                    buildJsonObject { put("entity_id", "todo.${l.id}"); put("name", l.name); put("open", l.items.count { it.status == "needs_action" }) }
                })
                "homecore/todo/create" -> buildJsonObject { put("entity_id", assist.todo.createList(m.s("name") ?: throw SystemApiException("invalid_format", "name is required"))) }
                "homecore/todo/delete" -> { assist.todo.deleteList(entity(m)); JsonNull }
                "homecore/virtual/list" -> domains.list()
                "homecore/virtual/create" -> buildJsonObject { put("entity_id", domains.create(m["config"] as? JsonObject ?: throw SystemApiException("invalid_format", "config is required"))) }
                "homecore/virtual/delete" -> { domains.delete(entity(m)); JsonNull }
                "alarm_control_panel/codes/set" -> {
                    val code = m.s("code") ?: throw SystemApiException("invalid_format", "code is required")
                    domains.setAlarmCode(entity(m), m.s("name") ?: "default", code, m.s("user_id")); JsonNull
                }
                "alarm_control_panel/codes/remove" -> { domains.removeAlarmCode(entity(m), m.s("name") ?: throw SystemApiException("invalid_format", "name is required")); JsonNull }
                "alarm_control_panel/clear_lockout" -> { domains.clearLockout(entity(m)); JsonNull }
                else -> null
            }
        } catch (e: ConfigException) {
            throw SystemApiException("invalid_format", e.message ?: "Invalid request")
        }
    }

    private fun entity(m: JsonObject) = m.s("entity_id") ?: throw SystemApiException("invalid_format", "entity_id is required")
    private fun JsonObject.s(k: String): String? = (this[k] as? JsonPrimitive)?.takeIf { it.isString }?.content

    companion object {
        val ADMIN = setOf(
            "assist/settings/get", "assist/settings/set", "assist/expose/set", "assist/aliases/set",
            "homecore/todo/delete", "homecore/virtual/list", "homecore/virtual/create", "homecore/virtual/delete",
            "alarm_control_panel/codes/set", "alarm_control_panel/codes/remove", "alarm_control_panel/clear_lockout",
            "assist/expose/list",
        )
        val COMMANDS = ADMIN + setOf(
            "conversation/process", "conversation/agent/info", "homecore/assist/draft_automation", "homecore/assist/timers",
            "todo/item/list", "todo/item/move", "homecore/todo/lists", "homecore/todo/create",
        )
    }
}
