package com.homecore.server.system

import com.homecore.smarthome.energy.EnergyPrefs
import com.homecore.smarthome.storage.KeyValueStore
import kotlinx.serialization.json.Json

/** Persists the Energy dashboard configuration. Invalid configurations are rejected, never stored. */
class EnergyStore(private val store: KeyValueStore) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Synchronized
    fun get(): EnergyPrefs = store.read(KEY)?.let { runCatching { json.decodeFromString<EnergyPrefs>(it) }.getOrNull() } ?: EnergyPrefs()

    @Synchronized
    fun save(prefs: EnergyPrefs) {
        prefs.validate()?.let { throw IllegalArgumentException(it) }
        store.write(KEY, json.encodeToString(EnergyPrefs.serializer(), prefs))
    }

    companion object { const val KEY = "server.energy_prefs" }
}
