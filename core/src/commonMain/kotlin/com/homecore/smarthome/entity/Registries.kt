package com.homecore.smarthome.entity

import com.homecore.smarthome.storage.KeyValueStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Area, device and entity registries. In memory, persisted as versioned JSON documents through an optional
 * [KeyValueStore] after every change (the app passes its settings-backed store, the server a file store).
 * Insertion order is kept. Thread-safe (copy-on-write maps updated with compare-and-set).
 */
class Registries(
    private val store: KeyValueStore? = null,
    /** Called with a human-readable message on recoverable storage problems (e.g. an unreadable document). */
    private val onWarning: (String) -> Unit = {},
) {
    // Per-registry persistence gates (see [persist]).
    private val areasGate = MutableStateFlow(IDLE)
    private val devicesGate = MutableStateFlow(IDLE)
    private val entitiesGate = MutableStateFlow(IDLE)
    private val floorsGate = MutableStateFlow(IDLE)
    private val labelsGate = MutableStateFlow(IDLE)

    private val _areas = MutableStateFlow(load(KEY_AREAS, Area.serializer()) { it.id })
    private val _devices = MutableStateFlow(load(KEY_DEVICES, DeviceEntry.serializer()) { it.id })
    private val _entities = MutableStateFlow(load(KEY_ENTITIES, EntityEntry.serializer()) { it.entityId })

    private val _floors = MutableStateFlow(load(KEY_FLOORS, Floor.serializer()) { it.id })
    private val _labels = MutableStateFlow(load(KEY_LABELS, Label.serializer()) { it.id })

    val floors: StateFlow<Map<String, Floor>> = _floors.asStateFlow()
    val labels: StateFlow<Map<String, Label>> = _labels.asStateFlow()
    val areas: StateFlow<Map<String, Area>> = _areas.asStateFlow()
    val devices: StateFlow<Map<String, DeviceEntry>> = _devices.asStateFlow()
    /** Keyed by entity id. */
    val entities: StateFlow<Map<String, EntityEntry>> = _entities.asStateFlow()

    // ------------------------------------------------------------------ areas

    fun area(id: String): Area? = _areas.value[id]

    fun upsertArea(area: Area): Area {
        update(_areas, areasGate, KEY_AREAS, Area.serializer()) { it + (area.id to area) }
        return area
    }

    /** Creates the area when missing; never renames an existing one (the user may have). */
    fun ensureArea(id: String, name: String): Area =
        _areas.value[id] ?: run {
            var result: Area? = null
            update(_areas, areasGate, KEY_AREAS, Area.serializer()) { m ->
                val existing = m[id]
                if (existing != null) { result = existing; m } else Area(id, name).also { result = it }.let { m + (id to it) }
            }
            result!!
        }

    fun removeArea(id: String) {
        update(_areas, areasGate, KEY_AREAS, Area.serializer()) { it - id }
        // Like HA: devices / entities in a deleted area become unassigned.
        update(_devices, devicesGate, KEY_DEVICES, DeviceEntry.serializer()) { m -> m.mapValues { (_, d) -> if (d.areaId == id) d.copy(areaId = null) else d } }
        update(_entities, entitiesGate, KEY_ENTITIES, EntityEntry.serializer()) { m -> m.mapValues { (_, e) -> if (e.areaId == id) e.copy(areaId = null) else e } }
    }

    // ------------------------------------------------------------------ floors and labels

    fun floor(id: String): Floor? = _floors.value[id]

    fun upsertFloor(floor: Floor): Floor {
        update(_floors, floorsGate, KEY_FLOORS, Floor.serializer()) { it + (floor.id to floor) }
        return floor
    }

    /** Removes the floor; its areas become floor-less (as in HA). */
    fun removeFloor(id: String) {
        update(_floors, floorsGate, KEY_FLOORS, Floor.serializer()) { it - id }
        update(_areas, areasGate, KEY_AREAS, Area.serializer()) { m -> m.mapValues { (_, a) -> if (a.floorId == id) a.copy(floorId = null) else a } }
    }

    fun label(id: String): Label? = _labels.value[id]

    fun upsertLabel(label: Label): Label {
        update(_labels, labelsGate, KEY_LABELS, Label.serializer()) { it + (label.id to label) }
        return label
    }

    /** Removes the label and takes it off every entity and device. */
    fun removeLabel(id: String) {
        update(_labels, labelsGate, KEY_LABELS, Label.serializer()) { it - id }
        update(_devices, devicesGate, KEY_DEVICES, DeviceEntry.serializer()) { m -> if (m.values.none { id in it.labels }) m else m.mapValues { (_, d) -> if (id in d.labels) d.copy(labels = d.labels - id) else d } }
        update(_entities, entitiesGate, KEY_ENTITIES, EntityEntry.serializer()) { m -> if (m.values.none { id in it.labels }) m else m.mapValues { (_, e) -> if (id in e.labels) e.copy(labels = e.labels - id) else e } }
    }

    // ------------------------------------------------------------------ devices

    fun device(id: String): DeviceEntry? = _devices.value[id]

    /** Inserts or replaces the device; returns the stored entry. */
    fun upsertDevice(device: DeviceEntry): DeviceEntry {
        update(_devices, devicesGate, KEY_DEVICES, DeviceEntry.serializer()) { m -> if (m[device.id] == device) m else m + (device.id to device) }
        return device
    }

    fun removeDevice(id: String) {
        update(_devices, devicesGate, KEY_DEVICES, DeviceEntry.serializer()) { it - id }
        update(_entities, entitiesGate, KEY_ENTITIES, EntityEntry.serializer()) { m -> m.mapValues { (_, e) -> if (e.deviceId == id) e.copy(deviceId = null) else e } }
    }

    // ------------------------------------------------------------------ entities

    fun entity(entityId: String): EntityEntry? = _entities.value[entityId]

    fun entityByUniqueId(platform: String, uniqueId: String): EntityEntry? =
        _entities.value.values.firstOrNull { it.platform == platform && it.uniqueId == uniqueId }

    fun entitiesOfDevice(deviceId: String): List<EntityEntry> = _entities.value.values.filter { it.deviceId == deviceId }

    /**
     * Returns the entry for ([platform], [uniqueId]), registering it under a free entity id derived from
     * `domain.suggestedObjectId` (`_2`, `_3`… on collision) when new. An existing entry keeps its entity id;
     * [refresh] updates its non-user fields.
     */
    fun getOrCreateEntity(
        domain: String,
        platform: String,
        uniqueId: String,
        suggestedObjectId: String,
        refresh: (EntityEntry) -> EntityEntry = { it },
    ): EntityEntry {
        var result: EntityEntry? = null
        update(_entities, entitiesGate, KEY_ENTITIES, EntityEntry.serializer()) { m ->
            val existing = m.values.firstOrNull { it.platform == platform && it.uniqueId == uniqueId }
            if (existing != null) {
                val next = refresh(existing)
                result = next
                if (next == existing) m else m + (existing.entityId to next)
            } else {
                val base = "$domain.${slugify(suggestedObjectId).ifEmpty { slugify(uniqueId) }.ifEmpty { "entity" }}"
                var id = base
                var n = 2
                while (id in m) id = "${base}_${n++}"
                val created = refresh(EntityEntry(entityId = id, uniqueId = uniqueId, platform = platform))
                result = created
                m + (id to created)
            }
        }
        return result!!
    }

    fun updateEntity(entityId: String, f: (EntityEntry) -> EntityEntry): EntityEntry? {
        var result: EntityEntry? = null
        update(_entities, entitiesGate, KEY_ENTITIES, EntityEntry.serializer()) { m ->
            val cur = m[entityId]
            if (cur == null) { result = null; m } else f(cur).let { result = it; m + (entityId to it) }
        }
        return result
    }

    /**
     * Gives the entity a new id (keeps its unique id, so its integration still finds it). Fails (null) when [from] is
     * unknown or [to] is taken; the caller moves the state.
     */
    fun renameEntity(from: String, to: String): EntityEntry? {
        var result: EntityEntry? = null
        update(_entities, entitiesGate, KEY_ENTITIES, EntityEntry.serializer()) { m ->
            val cur = m[from]
            if (cur == null || to in m) { result = null; m } else {
                val moved = cur.copy(entityId = to)
                result = moved
                // Keep insertion order: rebuild the map with the key swapped in place.
                LinkedHashMap<String, EntityEntry>().also { out -> m.forEach { (k, v) -> if (k == from) out[to] = moved else out[k] = v } }
            }
        }
        return result
    }

    fun removeEntity(entityId: String) {
        update(_entities, entitiesGate, KEY_ENTITIES, EntityEntry.serializer()) { it - entityId }
    }

    /** Area of an entity: its own override, else its device's. */
    fun areaOf(entityId: String): String? {
        val e = _entities.value[entityId] ?: return null
        return e.areaId ?: e.deviceId?.let { _devices.value[it]?.areaId }
    }

    /** Removes the devices of [integrationId] and every entity it registered (platform = integration id). */
    fun removeIntegration(integrationId: String) {
        update(_devices, devicesGate, KEY_DEVICES, DeviceEntry.serializer()) { m ->
            if (m.values.none { it.integrationId == integrationId }) m else m.filterValues { it.integrationId != integrationId }
        }
        update(_entities, entitiesGate, KEY_ENTITIES, EntityEntry.serializer()) { m ->
            if (m.values.none { it.platform == integrationId }) m else m.filterValues { it.platform != integrationId }
        }
    }

    // ------------------------------------------------------------------ persistence

    private fun <T> load(key: String, serializer: KSerializer<T>, id: (T) -> String): Map<String, T> {
        val raw = store?.read(key) ?: return emptyMap()
        val doc = runCatching { json.decodeFromString(Document.serializer(serializer), raw) }.getOrNull()
        val problem = when {
            doc == null -> "unreadable"
            doc.version > VERSION -> "written by a newer version (${doc.version} > $VERSION)"
            else -> null
        }
        if (problem != null) {
            // Never silently wipe user data: keep the raw document aside before the next write replaces it.
            store.write("$key.corrupt", raw)
            onWarning("Registry '$key' is $problem; kept a copy in '$key.corrupt' and starting empty")
            return emptyMap()
        }
        val map = LinkedHashMap<String, T>()
        doc!!.items.forEach { map[id(it)] = it }
        return map
    }

    private inline fun <T> update(
        flow: MutableStateFlow<Map<String, T>>,
        gate: MutableStateFlow<Int>,
        key: String,
        serializer: KSerializer<T>,
        f: (Map<String, T>) -> Map<String, T>,
    ) {
        while (true) {
            val prev = flow.value
            val next = f(prev)
            if (next === prev) return
            if (flow.compareAndSet(prev, next)) {
                persist(flow, gate, key, serializer)
                return
            }
        }
    }

    /**
     * Serialises writes per registry without locks: one thread at a time is the writer and keeps re-reading the
     * flow until no other update arrived meanwhile, so the last write always equals the final in-memory state
     * (a stale snapshot can never be written after a newer one). A thread arriving while a write is running
     * only marks it dirty and returns; the running writer persists its change.
     */
    private fun <T> persist(flow: MutableStateFlow<Map<String, T>>, gate: MutableStateFlow<Int>, key: String, serializer: KSerializer<T>) {
        val store = store ?: return
        while (true) {
            val g = gate.value
            if (g == IDLE) { if (gate.compareAndSet(IDLE, WRITING)) break } else if (gate.compareAndSet(g, DIRTY)) return
        }
        while (true) {
            val snapshot = flow.value
            try {
                store.write(key, json.encodeToString(Document.serializer(serializer), Document(VERSION, snapshot.values.toList())))
            } catch (t: Throwable) {
                gate.value = IDLE
                throw t
            }
            if (gate.compareAndSet(WRITING, IDLE)) return
            gate.value = WRITING // was DIRTY: another update landed, write again
        }
    }

    @Serializable
    private data class Document<T>(val version: Int, val items: List<T>)

    companion object {
        const val VERSION = 1
        private const val IDLE = 0
        private const val WRITING = 1
        private const val DIRTY = 2
        const val KEY_AREAS = "core.area_registry"
        const val KEY_DEVICES = "core.device_registry"
        const val KEY_ENTITIES = "core.entity_registry"
        const val KEY_FLOORS = "core.floor_registry"
        const val KEY_LABELS = "core.label_registry"
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }
    }
}

/** `Kitchen Ceiling-Light 2` → `kitchen_ceiling_light_2`. Non-ASCII letters are dropped (Arabic names fall back to ids). */
fun slugify(text: String): String =
    text.lowercase()
        .map { if (it in 'a'..'z' || it in '0'..'9') it else '_' }
        .joinToString("")
        .replace(Regex("_+"), "_")
        .trim('_')
