package com.homecore.server

import com.homecore.server.auth.TokenStore
import com.homecore.server.storage.HeadlessPreferences
import com.homecore.smarthome.debug.DebugLogger
import com.homecore.smarthome.entity.ServiceCall
import com.homecore.smarthome.entity.ServiceHandler
import com.homecore.smarthome.repository.LocalHubRepository
import com.homecore.smarthome.storage.InMemoryKeyValueStore
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * A headless hub on the entity layer with an in-memory store, one entity (`switch.fake_plug`) and a fake
 * integration: a `switch.turn_on` service handler that records its calls and switches the entity on.
 */
class ServerHarness : AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val http = HttpClient(CIO)
    private val store = InMemoryKeyValueStore()
    val hub = LocalHubRepository(scope, DebugLogger(), HeadlessPreferences(store), http, useEntityLayer = true) {}
    val entities = requireNotNull(hub.entityRuntime)
    val tokens = TokenStore(store)
    val owner: String = requireNotNull(tokens.bootstrapOwner())
    val ctx = ServerContext(entities, tokens, locationName = "Test home")
    val fakeCalls = mutableListOf<ServiceCall>()

    init {
        entities.states.set("switch.fake_plug", "off", buildJsonObject { put("friendly_name", "Fake plug") })
        entities.services.register("switch", "turn_on", ServiceHandler { call ->
            fakeCalls += call
            call.entityIds.forEach { entities.states.set(it, "on") }
        })
    }

    override fun close() {
        scope.cancel()
        http.close()
    }
}
