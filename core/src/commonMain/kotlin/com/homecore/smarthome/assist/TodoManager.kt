package com.homecore.smarthome.assist

import com.homecore.smarthome.automation.ConfigException
import com.homecore.smarthome.automation.JsonDocStore
import com.homecore.smarthome.entity.EntityRuntime
import com.homecore.smarthome.entity.EntityServiceHandler
import com.homecore.smarthome.entity.slugify
import com.homecore.smarthome.entity.newContextId
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

@Serializable
data class TodoItem(
    val uid: String,
    val summary: String,
    val status: String = NEEDS_ACTION,
    val description: String? = null,
    val due: String? = null,
) {
    companion object {
        const val NEEDS_ACTION = "needs_action"
        const val COMPLETED = "completed"
    }
}

@Serializable
data class TodoList(val id: String, val name: String, val items: List<TodoItem> = emptyList())

/**
 * Local to-do lists (`todo.*`, HA's `local_todo` / `shopping_list`). The state is the number of open items. Services:
 * `todo.add_item`, `update_item`, `remove_item`, `remove_completed_items`, `get_items` (with a response); the WebSocket
 * adds `todo/item/list` and `todo/item/move`. A `todo.shopping_list` exists from the start.
 */
class TodoManager(private val runtime: EntityRuntime, private val docs: JsonDocStore) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val _lists = MutableStateFlow(load())
    val lists: StateFlow<Map<String, TodoList>> = _lists.asStateFlow()
    private val unregister = ArrayList<() -> Unit>()

    private fun load(): Map<String, TodoList> {
        val stored = docs.readList(KEY).mapNotNull { runCatching { json.decodeFromJsonElement(TodoList.serializer(), it) }.getOrNull() }
        val m = LinkedHashMap<String, TodoList>()
        stored.forEach { m[it.id] = it }
        if (SHOPPING !in m) m[SHOPPING] = TodoList(SHOPPING, "Shopping list")
        return m
    }

    fun start() {
        _lists.value.values.forEach(::publish)
        fun owns(id: String) = id.startsWith("todo.") && id.removePrefix("todo.") in _lists.value
        fun reg(service: String, h: suspend (String, JsonObject) -> JsonElement?) {
            unregister += runtime.services.registerScoped("todo", service, ::owns, EntityServiceHandler { call ->
                val out = LinkedHashMap<String, JsonElement>()
                for (id in call.entityIds) h(id, call.data)?.let { out[id] = it }
                out.ifEmpty { null }
            })
        }
        reg("add_item") { id, d -> add(id, d.s("item") ?: throw ConfigException("item is required"), d.s("description"), d.s("due_date") ?: d.s("due_datetime")); null }
        reg("update_item") { id, d ->
            update(id, d.s("item") ?: throw ConfigException("item is required"), d.s("rename"), d.s("status"), d.s("description")); null
        }
        reg("remove_item") { id, d ->
            val items = when (val e = d["item"]) {
                is JsonArray -> e.mapNotNull { (it as? JsonPrimitive)?.content }
                is JsonPrimitive -> listOf(e.content)
                else -> throw ConfigException("item is required")
            }
            remove(id, items); null
        }
        reg("remove_completed_items") { id, _ -> modify(id) { l -> l.copy(items = l.items.filter { it.status != TodoItem.COMPLETED }) }; null }
        reg("get_items") { id, d ->
            val status = when (val e = d["status"]) { is JsonArray -> e.mapNotNull { (it as? JsonPrimitive)?.content }.toSet(); is JsonPrimitive -> setOf(e.content); else -> null }
            buildJsonObject { put("items", itemsJson(id, status)) }
        }
    }

    fun stop() {
        unregister.forEach { it() }; unregister.clear()
        _lists.value.keys.forEach { runtime.states.remove("todo.$it") }
    }

    fun listIdFor(entityId: String): String {
        val id = entityId.removePrefix("todo.")
        if (id !in _lists.value) throw ConfigException("Unknown to-do list $entityId")
        return id
    }

    fun items(entityId: String): List<TodoItem> = _lists.value[listIdFor(entityId)]!!.items

    fun itemsJson(entityId: String, status: Set<String>? = null): JsonArray = JsonArray(items(entityId)
        .filter { status == null || it.status in status }
        .map { json.encodeToJsonElement(TodoItem.serializer(), it) })

    fun add(entityId: String, summary: String, description: String? = null, due: String? = null): TodoItem {
        val text = summary.trim()
        if (text.isEmpty() || text.length > 255) throw ConfigException("item must be 1 to 255 characters")
        val item = TodoItem(newContextId().take(12).lowercase(), text, description = description?.take(1000), due = due)
        modify(entityId) { l ->
            if (l.items.size >= MAX_ITEMS) throw ConfigException("The list is full ($MAX_ITEMS items)")
            l.copy(items = l.items + item)
        }
        return item
    }

    fun update(entityId: String, item: String, rename: String?, status: String?, description: String?) {
        if (status != null && status != TodoItem.NEEDS_ACTION && status != TodoItem.COMPLETED) throw ConfigException("status must be needs_action or completed")
        modify(entityId) { l ->
            val idx = find(l, item)
            val cur = l.items[idx]
            val next = cur.copy(
                summary = rename?.trim()?.takeIf { it.isNotEmpty() }?.take(255) ?: cur.summary,
                status = status ?: cur.status,
                description = description ?: cur.description,
            )
            l.copy(items = l.items.toMutableList().also { it[idx] = next })
        }
    }

    fun remove(entityId: String, items: List<String>) = modify(entityId) { l ->
        val drop = items.map { l.items[find(l, it)].uid }.toSet()
        l.copy(items = l.items.filter { it.uid !in drop })
    }

    /** Moves [uid] right after [previousUid] (to the top when null). */
    fun move(entityId: String, uid: String, previousUid: String?) = modify(entityId) { l ->
        val item = l.items.firstOrNull { it.uid == uid } ?: throw ConfigException("Item not found")
        val rest = l.items.filter { it.uid != uid }.toMutableList()
        val at = if (previousUid == null) 0 else rest.indexOfFirst { it.uid == previousUid }.takeIf { it >= 0 }?.plus(1) ?: throw ConfigException("previous_uid not found")
        rest.add(at, item)
        l.copy(items = rest)
    }

    fun createList(name: String): String {
        val clean = name.trim().take(64)
        if (clean.isEmpty()) throw ConfigException("name is required")
        val base = slugify(clean).ifEmpty { "list" }
        var id = base
        var n = 2
        while (id in _lists.value) id = "${base}_${n++}"
        if (_lists.value.size >= MAX_LISTS) throw ConfigException("Too many lists")
        _lists.update { it + (id to TodoList(id, clean)) }
        persist(); publish(_lists.value[id]!!)
        return "todo.$id"
    }

    fun deleteList(entityId: String) {
        val id = listIdFor(entityId)
        if (id == SHOPPING) throw ConfigException("The shopping list cannot be deleted")
        _lists.update { it - id }
        persist(); runtime.states.remove(entityId)
    }

    private fun find(l: TodoList, item: String): Int =
        l.items.indexOfFirst { it.uid == item }.takeIf { it >= 0 }
            ?: l.items.indexOfFirst { it.summary.equals(item, ignoreCase = true) }.takeIf { it >= 0 }
            ?: throw ConfigException("Item '$item' not found")

    private fun modify(entityId: String, f: (TodoList) -> TodoList) {
        val id = listIdFor(entityId)
        _lists.update { m -> m + (id to f(m[id]!!)) }
        persist(); publish(_lists.value[id]!!)
    }

    private fun persist() = docs.writeList(KEY, _lists.value.values.map { json.encodeToJsonElement(TodoList.serializer(), it).jsonObject })

    private fun publish(l: TodoList) {
        runtime.states.set("todo.${l.id}", l.items.count { it.status == TodoItem.NEEDS_ACTION }.toString(), buildJsonObject {
            put("friendly_name", l.name)
            if (l.id == SHOPPING) put("friendly_name_ar", "قائمة التسوق")
            put("supported_features", 1 or 2 or 4 or 8)
            put("icon", if (l.id == SHOPPING) "mdi:cart" else "mdi:clipboard-list")
        })
    }

    private fun JsonObject.s(k: String): String? = (this[k] as? JsonPrimitive)?.takeIf { it.isString }?.content

    companion object {
        const val KEY = "core.todo"
        const val SHOPPING = "shopping_list"
        const val SHOPPING_ENTITY = "todo.shopping_list"
        const val MAX_ITEMS = 500
        const val MAX_LISTS = 50
    }
}
