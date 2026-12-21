package com.homecore.smarthome.system

import com.homecore.smarthome.model.BackendType
import com.homecore.smarthome.storage.PreferencesStorage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * Keeps the app pointed at a reachable address of its HomeCore server. The user lists an internal address (home Wi-Fi) and
 * an external one (reverse proxy or VPN); every time something may have changed ([triggers]: the network changed, the
 * connection dropped) the endpoints are tried in the order [EndpointSelector] gives (internal first at home, external
 * first elsewhere) and the first that answers becomes the hub address. The access token is never touched, and nothing
 * happens unless the app is in server mode with at least two addresses listed.
 */
class EndpointManager(
    private val prefs: PreferencesStorage,
    private val store: EndpointStore,
    private val probe: suspend (ServerEndpoint) -> Boolean,
    private val ssid: () -> String? = { null },
) {
    private var lastGood: ServerEndpoint? = null

    /** Chooses and applies once; returns the address now in use (null when the feature does not apply). */
    suspend fun reselect(): ServerEndpoint? {
        val cfg = prefs.hubConfig.value
        if (cfg.backend != BackendType.HOMECORE_SERVER) return null
        val endpoints = store.load()
        if (endpoints.size < 2) return null
        val chosen = EndpointSelector.choose(endpoints, ssid(), lastGood, probe) ?: return null
        lastGood = chosen
        if (cfg.host != chosen.host || cfg.httpPort != chosen.port || cfg.useTls != chosen.useTls) {
            prefs.setHubConfig(cfg.copy(host = chosen.host, httpPort = chosen.port, useTls = chosen.useTls))
        }
        return chosen
    }

    /** Re-selects at start and whenever [triggers] emits (a new emission cancels a selection still probing). */
    fun start(scope: CoroutineScope, triggers: Flow<*>): Job = scope.launch {
        triggers.collectLatest {
            try { reselect() } catch (e: CancellationException) { throw e } catch (_: Exception) { }
        }
    }
}
