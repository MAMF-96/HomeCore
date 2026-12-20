package com.homecore.smarthome.automation

import com.homecore.smarthome.entity.Context
import com.homecore.smarthome.entity.ServiceTarget
import com.homecore.smarthome.entity.StateMachine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** A scene provided by someone else (the app's legacy scenes): applying it runs [apply]. */
data class ExternalScene(val id: String, val name: String, val apply: suspend () -> Unit)

/**
 * `scene.*` entities: stored scenes (`{id, name, icon, entities: {entity_id: state | {state, attr…}}}`), dynamic
 * scenes from `scene.create` (kept in memory, as in HA) and external scenes. Applying a scene reproduces each
 * entity's state through the domain's services. The scene entity's state is the time it was last activated.
 */
class SceneManager(private val env: AutomationEnv, private val docs: JsonDocStore) {
    private sealed interface Kind {
        data class Stored(val raw: JsonObject) : Kind
        data class Dynamic(val entities: JsonObject) : Kind
        data class External(val scene: ExternalScene, val source: String) : Kind
    }

    private data class Item(val id: String, val entityId: String, val name: String, val kind: Kind)

    private val user = MutableStateFlow(docs.readList(KEY))
    private val external = MutableStateFlow<Map<String, List<ExternalScene>>>(emptyMap())
    private val dynamic = MutableStateFlow<Map<String, JsonObject>>(emptyMap())
    private val _items = MutableStateFlow<Map<String, Item>>(emptyMap())
    private val activated = MutableStateFlow<Map<String, String>>(emptyMap())
    private val lock = Mutex()
    private var started = false

    suspend fun start() = lock.withLock {
        if (started) return@withLock
        started = true
        registerServices()
        syncLocked()
    }

    suspend fun stop() = lock.withLock {
        _items.value.values.forEach { env.states.remove(it.entityId) }
        _items.value = emptyMap()
        started = false
    }

    suspend fun reload() = lock.withLock {
        user.value = docs.readList(KEY)
        syncLocked()
    }

    fun configs(): List<JsonObject> = user.value
    fun config(id: String): JsonObject? = user.value.firstOrNull { it.str("id") == id }

    /** Entity id of scene [id] (stored, external or dynamic). */
    fun entityIdOf(id: String): String? = _items.value.values.firstOrNull { it.id == id }?.entityId

    suspend fun save(id: String, raw: JsonObject): JsonObject {
        val item = JsonObject(raw + ("id" to JsonPrimitive(id)))
        validate(item)
        lock.withLock {
            user.update { l -> if (l.any { it.str("id") == id }) l.map { if (it.str("id") == id) item else it } else l + item }
            docs.writeList(KEY, user.value)
            syncLocked()
        }
        return item
    }

    suspend fun delete(id: String) = lock.withLock {
        if (user.value.none { it.str("id") == id }) throw ConfigException("Scene '$id' not found")
        user.update { l -> l.filterNot { it.str("id") == id } }
        docs.writeList(KEY, user.value)
        syncLocked()
    }

    suspend fun setExternal(source: String, scenes: List<ExternalScene>) = lock.withLock {
        external.update { it + (source to scenes) }
        syncLocked()
    }

    /** Current states of [entityIds] in scene format (state plus the attributes a scene can reproduce). */
    fun capture(entityIds: Collection<String>): JsonObject = JsonObject(entityIds.mapNotNull { id ->
        val s = env.state(id) ?: return@mapNotNull null
        val attrs = s.attributes.filterKeys { it in REPRODUCIBLE }
        id to (if (attrs.isEmpty()) JsonPrimitive(s.state) else JsonObject(mapOf("state" to JsonPrimitive(s.state)) + attrs))
    }.toMap())

    /** Activates scene entity [entityId]. */
    suspend fun activate(entityId: String, context: Context = Context()) {
        val item = _items.value[entityId] ?: throw ConfigException("Unknown scene $entityId")
        when (val k = item.kind) {
            is Kind.Stored -> apply(k.raw["entities"] as? JsonObject ?: JsonObject(emptyMap()), context)
            is Kind.Dynamic -> apply(k.entities, context)
            is Kind.External -> k.scene.apply()
        }
        activated.update { it + (entityId to env.now().toString()) }
        publish(item)
    }

    /** Reproduces [entities] (`{entity_id: state | {state, attributes…}}`); failures are logged, the rest still applies. */
    suspend fun apply(entities: JsonObject, context: Context = Context()) {
        for ((entityId, target) in entities) {
            try {
                reproduce(entityId, target, context)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                env.warn("Scene: could not set $entityId: ${e.message}")
            }
        }
    }

    private suspend fun reproduce(entityId: String, target: JsonElement, context: Context) {
        val obj = target as? JsonObject
        val state = (if (obj != null) obj["state"] as? JsonPrimitive else target as? JsonPrimitive)?.content
        val attrs = obj?.filterKeys { it != "state" } ?: emptyMap()
        val domain = entityId.substringBefore('.')
        suspend fun call(service: String, data: Map<String, JsonElement> = emptyMap(), d: String = domain) {
            if (!env.services.has(d, service)) throw ConfigException("$d.$service is not available")
            env.services.call(d, service, JsonObject(data), ServiceTarget.entities(entityId), Context(parentId = context.id)).getOrThrow()
        }
        when (domain) {
            "light" -> if (state == "off") call("turn_off") else call("turn_on", attrs.filterKeys { it in LIGHT_ATTRS })
            "climate" -> {
                if (state == "off") call("turn_off")
                else {
                    val temp = attrs["temperature"]
                    if (temp != null) call("set_temperature", buildMap { put("temperature", temp); state?.let { put("hvac_mode", JsonPrimitive(it)) } })
                    else if (state != null) call("set_hvac_mode", mapOf("hvac_mode" to JsonPrimitive(state)))
                }
            }
            "cover" -> {
                attrs["current_position"]?.let { call("set_cover_position", mapOf("position" to it)) }
                    ?: when (state) { "open" -> call("open_cover"); "closed" -> call("close_cover"); else -> Unit }
            }
            "lock" -> when (state) { "locked" -> call("lock"); "unlocked" -> call("unlock"); else -> Unit }
            "input_number", "number" -> state?.let { call("set_value", mapOf("value" to JsonPrimitive(it.toDoubleOrNull() ?: return))) }
            "input_select", "select" -> state?.let { call("select_option", mapOf("option" to JsonPrimitive(it))) }
            "input_text", "text" -> state?.let { call("set_value", mapOf("value" to JsonPrimitive(it))) }
            "counter" -> state?.toLongOrNull()?.let { call("set_value", mapOf("value" to JsonPrimitive(it))) }
            "input_datetime" -> state?.let { s ->
                val key = when { ':' in s && '-' in s -> "datetime"; ':' in s -> "time"; else -> "date" }
                call("set_datetime", mapOf(key to JsonPrimitive(s)))
            }
            "scene" -> call("turn_on")
            else -> when (state) {
                "on" -> call("turn_on", attrs.filterKeys { it == "percentage" })
                "off" -> call("turn_off")
                else -> env.warn("Scene: don't know how to set $domain to '$state'")
            }
        }
    }

    private fun validate(item: JsonObject) {
        item.str("name") ?: throw ConfigException("A scene needs a name")
        val entities = item["entities"] as? JsonObject ?: throw ConfigException("A scene needs entities")
        entities.keys.forEach { if (!StateMachine.isValidEntityId(it)) throw ConfigException("Invalid entity id '$it'") }
    }

    private fun syncLocked() {
        if (!started) return
        val next = LinkedHashMap<String, Item>()
        for (raw in user.value) {
            val id = raw.str("id") ?: continue
            val name = raw.str("name") ?: id
            val entityId = env.runtime.registries.getOrCreateEntity("scene", "scene", id, name) { it.copy(originalName = name) }.entityId
            next[entityId] = Item(id, entityId, name, Kind.Stored(raw))
        }
        for ((src, scenes) in external.value) for (s in scenes) {
            val entityId = env.runtime.registries.getOrCreateEntity("scene", src, s.id, s.name) { it.copy(originalName = s.name) }.entityId
            next.getOrPut(entityId) { Item(s.id, entityId, s.name, Kind.External(s, src)) }
        }
        for ((id, entities) in dynamic.value) next.getOrPut("scene.$id") { Item(id, "scene.$id", id, Kind.Dynamic(entities)) }
        val gone = _items.value.keys - next.keys
        gone.forEach { env.states.remove(it) }
        _items.value = next
        next.values.forEach(::publish)
    }

    private fun publish(item: Item) {
        env.states.set(item.entityId, activated.value[item.entityId] ?: "unknown", buildJsonObject {
            put("friendly_name", item.name)
            put("id", item.id)
            when (val k = item.kind) {
                is Kind.Stored -> {
                    put("entity_id", JsonArray((k.raw["entities"] as? JsonObject)?.keys.orEmpty().map(::JsonPrimitive)))
                    k.raw.str("icon")?.let { put("icon", it) }
                }
                is Kind.Dynamic -> put("entity_id", JsonArray(k.entities.keys.map(::JsonPrimitive)))
                is Kind.External -> put("source", k.source)
            }
        })
    }

    private fun registerServices() {
        val s = env.services
        s.register("scene", "turn_on") { call -> call.entityIds.forEach { activate(it, call.context) } }
        s.register("scene", "apply") { call ->
            apply(call.data["entities"] as? JsonObject ?: throw ConfigException("scene.apply needs entities"), call.context)
        }
        s.register("scene", "create") { call ->
            val id = call.data.str("scene_id")?.takeIf { Regex("^[a-z0-9_]+$").matches(it) } ?: throw ConfigException("scene.create needs a valid scene_id")
            val entities = (call.data["entities"] as? JsonObject ?: JsonObject(emptyMap())) +
                capture(strings(call.data["snapshot_entities"]))
            if (entities.isEmpty()) throw ConfigException("scene.create needs entities or snapshot_entities")
            lock.withLock {
                dynamic.update { it + (id to JsonObject(entities)) }
                syncLocked()
            }
        }
        s.register("scene", "delete") { call ->
            lock.withLock {
                val ids = call.entityIds.filter { e -> _items.value[e]?.kind is Kind.Dynamic }.map { it.removePrefix("scene.") }
                if (ids.isEmpty()) throw ConfigException("Only scenes created with scene.create can be deleted")
                dynamic.update { it - ids.toSet() }
                syncLocked()
            }
        }
        s.register("scene", "reload") { reload() }
    }

    companion object {
        const val KEY = "core.scenes"
        private val LIGHT_ATTRS = setOf("brightness", "brightness_pct", "color_temp_kelvin", "rgb_color", "hs_color", "xy_color", "effect", "transition")
        private val REPRODUCIBLE = setOf("brightness", "color_temp_kelvin", "rgb_color", "temperature", "current_position", "percentage")
    }
}
