package com.homecore.smarthome.entity

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** One entry of [StateMachine.setAll]. */
data class StateUpdate(
    val entityId: String,
    val state: String,
    val attributes: JsonObject = JsonObject(emptyMap()),
    val forceUpdate: Boolean = false,
)

/** A real change of one entity: [oldState] null = added, [newState] null = removed. */
data class StateChange(
    val entityId: String,
    val oldState: EntityState?,
    val newState: EntityState?,
)

/**
 * Current state of every entity. [set] only publishes (`state_changed` on the [EventBus] and [changes])
 * when the state string or the attributes actually differ, unless `forceUpdate` is set.
 * Safe to call from any thread / coroutine.
 *
 * Ordering: the state map is updated with compare-and-set, so [states] is always consistent, but events are
 * published after the swap and outside any lock. With several concurrent writers, events of different writers
 * can therefore be delivered in a different order than their state swaps; events of one writer stay ordered,
 * and each event carries its own old/new state. Consumers needing the truth should read [states].
 */
class StateMachine(
    private val bus: EventBus,
    private val time: TimeSource = TimeSource.System,
) {
    private val _states = MutableStateFlow<Map<String, EntityState>>(emptyMap())
    val states: StateFlow<Map<String, EntityState>> = _states.asStateFlow()

    private val _changes = MutableSharedFlow<StateChange>(extraBufferCapacity = 1024, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    /** Typed stream of real changes (same as `state_changed` events, without JSON). */
    val changes: SharedFlow<StateChange> = _changes.asSharedFlow()

    operator fun get(entityId: String): EntityState? = _states.value[entityId]

    fun entityIds(domain: String? = null): List<String> =
        _states.value.keys.filter { domain == null || it.substringBefore('.') == domain }

    /**
     * Sets [entityId] to [state] with [attributes]. Returns the stored state: the previous object (unchanged
     * timestamps) when nothing changed, else the new one.
     */
    fun set(
        entityId: String,
        state: String,
        attributes: JsonObject = JsonObject(emptyMap()),
        forceUpdate: Boolean = false,
        context: Context = Context(),
    ): EntityState {
        require(isValidEntityId(entityId)) { "Invalid entity id '$entityId'" }
        while (true) {
            val prevMap = _states.value
            val old = prevMap[entityId]
            val sameState = old != null && old.state == state
            if (sameState && old!!.attributes == attributes && !forceUpdate) return old
            val now = time.now()
            val next = EntityState(
                entityId = entityId,
                state = state,
                attributes = attributes,
                lastChanged = if (sameState) old!!.lastChanged else now,
                lastUpdated = now,
                context = context,
            )
            if (_states.compareAndSet(prevMap, prevMap + (entityId to next))) {
                publish(StateChange(entityId, old, next), context)
                return next
            }
        }
    }

    /**
     * Applies all [updates] and removes [removeIds] in one atomic swap of the state map (readers never see a
     * partial batch), then publishes one event per real change, in order. Later updates of the same entity win.
     * Returns the real changes.
     */
    fun setAll(
        updates: List<StateUpdate>,
        removeIds: Collection<String> = emptyList(),
        context: Context = Context(),
    ): List<StateChange> {
        updates.forEach { require(isValidEntityId(it.entityId)) { "Invalid entity id '${it.entityId}'" } }
        if (updates.isEmpty() && removeIds.isEmpty()) return emptyList()
        while (true) {
            val prevMap = _states.value
            val working = LinkedHashMap(prevMap)
            val changes = ArrayList<StateChange>()
            val now = time.now()
            for (u in updates) {
                val old = working[u.entityId]
                val sameState = old != null && old.state == u.state
                if (sameState && old!!.attributes == u.attributes && !u.forceUpdate) continue
                val next = EntityState(
                    entityId = u.entityId,
                    state = u.state,
                    attributes = u.attributes,
                    lastChanged = if (sameState) old!!.lastChanged else now,
                    lastUpdated = now,
                    context = context,
                )
                working[u.entityId] = next
                changes += StateChange(u.entityId, old, next)
            }
            for (id in removeIds) {
                val old = working.remove(id) ?: continue
                changes += StateChange(id, old, null)
            }
            if (changes.isEmpty()) return emptyList()
            if (_states.compareAndSet(prevMap, working)) {
                changes.forEach { publish(it, context) }
                return changes
            }
        }
    }

    /** Removes [entityId]; returns false when it did not exist. */
    fun remove(entityId: String, context: Context = Context()): Boolean {
        while (true) {
            val prevMap = _states.value
            val old = prevMap[entityId] ?: return false
            if (_states.compareAndSet(prevMap, prevMap - entityId)) {
                publish(StateChange(entityId, old, null), context)
                return true
            }
        }
    }

    private fun publish(change: StateChange, context: Context) {
        _changes.tryEmit(change)
        bus.fire(
            EventTypes.STATE_CHANGED,
            buildJsonObject {
                put("entity_id", change.entityId)
                put("old_state", change.oldState?.let { stateJson.encodeToJsonElement(EntityState.serializer(), it) } ?: JsonNull)
                put("new_state", change.newState?.let { stateJson.encodeToJsonElement(EntityState.serializer(), it) } ?: JsonNull)
            },
            context,
        )
    }

    companion object {
        private val stateJson = Json { encodeDefaults = true }
        private val ENTITY_ID = Regex("^[a-z0-9_]+\\.[a-z0-9_]+$")

        fun isValidEntityId(id: String): Boolean = ENTITY_ID.matches(id)
    }
}
