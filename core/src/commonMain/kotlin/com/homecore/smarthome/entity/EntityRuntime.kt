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

    /**
     * Turns a `media-source://` id into a URL a speaker can fetch (the server signs a short-lived one); null where no
     * media source exists. `media_player.play_media` consults it before handing the id to a player.
     */
    var mediaSourceResolver: (suspend (String) -> String?)? = null
}
