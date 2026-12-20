package com.homecore.smarthome.entity

import com.homecore.smarthome.storage.KeyValueStore

/**
 * The entity layer in one place: [bus], [states], [registries] (persisted through [store] when given) and
 * [services]. One instance per hub (embedded Local Hub today, the server later).
 */
class EntityRuntime(
    store: KeyValueStore? = null,
    val time: TimeSource = TimeSource.System,
    onWarning: (String) -> Unit = {},
) {
    val bus = EventBus(time)
    val states = StateMachine(bus, time)
    val registries = Registries(store, onWarning)
    val services = ServiceRegistry(bus, states, registries)
}
