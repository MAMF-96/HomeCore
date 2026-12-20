package com.homecore.smarthome.automation.helpers

import com.homecore.smarthome.automation.AutomationEnv
import com.homecore.smarthome.automation.ConfigException
import com.homecore.smarthome.automation.JsonDocStore
import com.homecore.smarthome.entity.slugify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.time.Duration.Companion.seconds

/**
 * Helper entities managed from the UI / API (HA storage collections): `input_boolean`, `input_number`,
 * `input_select`, `input_text`, `input_datetime`, `input_button`, `counter`, `timer`, `schedule`, `template`
 * (sensor / binary_sensor), `utility_meter`, `derivative`, `min_max`, `threshold`. Configs are stored per type;
 * values that survive restarts (input_*, counter, timer, utility_meter) are saved at most every few seconds.
 */
class HelperManager(private val env: AutomationEnv, private val docs: JsonDocStore) {
    val types: Map<String, HelperType> = listOf(
        InputBoolean.TYPE, InputNumber.TYPE, InputSelect.TYPE, InputText.TYPE, InputDatetime.TYPE, InputButton.TYPE,
        Counter.TYPE, Timer.TYPE, Schedule.TYPE, TemplateEntity.TYPE, UtilityMeter.TYPE, Derivative.TYPE, MinMax.TYPE, Threshold.TYPE,
    ).associateBy { it.type }

    /** A started helper and its [type]. */
    class Running(val helper: Helper, val type: String, internal val scope: CoroutineScope)

    private val configs = MutableStateFlow(types.keys.associateWith { docs.readList(key(it)) })
    private val running = MutableStateFlow<Map<String, Running>>(emptyMap())
    private val restoreDoc = (docs.readObject(KEY_RESTORE) ?: JsonObject(emptyMap())).toMutableMap()
    private val dirty = MutableStateFlow(0)
    private val lock = Mutex()
    private var scope: CoroutineScope? = null

    /** Entity id → helper. */
    val helpers: StateFlow<Map<String, Running>> get() = running.asStateFlow()

    suspend fun start(parent: CoroutineScope) = lock.withLock {
        if (scope != null) return@withLock
        val sc = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext.job))
        scope = sc
        registerServices()
        types.keys.forEach { syncLocked(it) }
        // Debounced persistence of restore data.
        sc.launch {
            dirty.collectLatest { n ->
                if (n == 0) return@collectLatest
                delay(2.seconds)
                saveRestore()
            }
        }
    }

    suspend fun stop() = lock.withLock {
        saveRestore()
        running.value.values.forEach { it.helper.stop(); env.states.remove(it.helper.entityId) }
        running.value = emptyMap()
        scope?.coroutineContext?.job?.cancelAndJoin()
        scope = null
    }

    fun list(type: String): List<JsonObject> = configs.value[requireType(type).type].orEmpty()

    /** Creates a helper of [type]; the id is derived from the name (unique across all helpers). */
    suspend fun create(type: String, data: JsonObject): JsonObject {
        val t = requireType(type)
        val normalized = t.normalize(JsonObject(data - "id"))
        return lock.withLock {
            val base = slugify(normalized.string("name") ?: type).ifEmpty { type }
            val taken = configs.value.values.flatten().mapNotNull { it.string("id") }.toSet() + running.value.keys.map { it.substringAfter('.') }
            var id = base
            var n = 2
            while (id in taken || env.state("${t.entityDomain(normalized)}.$id") != null) id = "${base}_${n++}"
            val item = JsonObject(mapOf("id" to JsonPrimitive(id)) + normalized)
            write(type, list(type) + item)
            syncLocked(type)
            item
        }
    }

    suspend fun update(type: String, id: String, data: JsonObject): JsonObject {
        val t = requireType(type)
        return lock.withLock {
            val existing = list(type).firstOrNull { it.string("id") == id } ?: throw ConfigException("$type '$id' not found")
            val merged = t.normalize(JsonObject(existing + data - "id"))
            if (t.entityDomain(merged) != t.entityDomain(existing)) throw ConfigException("The entity type cannot be changed")
            val item = JsonObject(mapOf("id" to JsonPrimitive(id)) + merged)
            write(type, list(type).map { if (it.string("id") == id) item else it })
            syncLocked(type)
            item
        }
    }

    suspend fun delete(type: String, id: String) {
        requireType(type)
        lock.withLock {
            if (list(type).none { it.string("id") == id }) throw ConfigException("$type '$id' not found")
            write(type, list(type).filterNot { it.string("id") == id })
            syncLocked(type)
        }
    }

    /** Re-reads every stored helper (HA `<domain>.reload`). */
    suspend fun reload() = lock.withLock {
        configs.value = types.keys.associateWith { docs.readList(key(it)) }
        types.keys.forEach { syncLocked(it) }
    }

    // ------------------------------------------------------------------ internals

    private fun requireType(type: String) = types[type] ?: throw ConfigException("Unknown helper type '$type'")
    private fun key(type: String) = "core.helpers.$type"

    private fun write(type: String, items: List<JsonObject>) {
        configs.value = configs.value + (type to items)
        docs.writeList(key(type), items)
    }

    private fun syncLocked(type: String) {
        val sc = scope ?: return
        val t = types.getValue(type)
        val wanted = list(type).associateBy { "${t.entityDomain(it)}.${it.string("id")}" }
        val current = running.value.filterValues { it.type == type }
        val next = running.value.toMutableMap()
        for ((entityId, r) in current) {
            val cfg = wanted[entityId]
            if (cfg == null || cfg != r.helper.config) {
                r.helper.stop()
                r.scope.coroutineContext.job.cancel()
                next.remove(entityId)
                if (cfg == null) { env.states.remove(entityId); restoreDoc.remove(entityId); dirty.value++ }
            }
        }
        for ((entityId, cfg) in wanted) {
            if (entityId in next) continue
            val helper = try { t.create(env, cfg.string("id")!!, cfg) } catch (e: Exception) { env.error("Helper $entityId: ${e.message}"); continue }
            val hs = CoroutineScope(sc.coroutineContext + SupervisorJob(sc.coroutineContext.job))
            helper.onChanged = { helper.restoreData()?.let { restoreDoc[helper.entityId] = it; dirty.value++ } }
            try {
                helper.start(hs, restoreDoc[entityId] as? JsonObject)
            } catch (e: Exception) {
                env.error("Helper $entityId failed to start: ${e.message}")
                hs.coroutineContext.job.cancel()
                continue
            }
            next[entityId] = Running(helper, type, hs)
        }
        running.value = next
    }

    private fun saveRestore() {
        running.value.values.forEach { r -> r.helper.restoreData()?.let { restoreDoc[r.helper.entityId] = it } }
        docs.writeObject(KEY_RESTORE, JsonObject(restoreDoc.toMap()))
    }

    private fun registerServices() {
        val byDomain = LinkedHashMap<String, MutableSet<String>>()
        types.values.forEach { t -> t.services.forEach { (d, names) -> byDomain.getOrPut(d) { LinkedHashSet() } += names } }
        for ((domain, names) in byDomain) for (name in names) {
            env.services.register(domain, name) { call ->
                // Helper services address helper entities; utility_meter services target sensor entities.
                val ids = if (domain == "utility_meter") env.services.resolve(call.target, "sensor") else call.entityIds
                val targets = ids.mapNotNull { running.value[it] }.filter { r -> types[r.type]?.services?.get(domain)?.contains(name) == true }.map { it.helper }
                if (targets.isEmpty()) throw ConfigException("$domain.$name: no matching helper entities")
                targets.forEach { it.service(name, call.data) }
            }
        }
        for (domain in listOf("input_boolean", "input_number", "input_select", "input_text", "input_datetime", "input_button", "counter", "timer", "schedule")) {
            if (!env.services.has(domain, "reload")) env.services.register(domain, "reload") { reload() }
        }
    }

    companion object {
        const val KEY_RESTORE = "core.helpers.restore"
    }
}
