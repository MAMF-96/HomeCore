package com.homecore.smarthome.storage

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/**
 * Minimal string key/value persistence for larger JSON documents (registries, hub state).
 * The app backs it with multiplatform-settings; the server will back it with files.
 */
interface KeyValueStore {
    fun read(key: String): String?
    fun write(key: String, value: String)
}

/** In-memory [KeyValueStore] (tests, previews). Thread-safe: the immutable map is swapped atomically. */
class InMemoryKeyValueStore(initial: Map<String, String> = emptyMap()) : KeyValueStore {
    private val map = MutableStateFlow(initial.toMap())
    override fun read(key: String): String? = map.value[key]
    override fun write(key: String, value: String) { map.update { it + (key to value) } }
    fun snapshot(): Map<String, String> = map.value
}
