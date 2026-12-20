package com.homecore.server

import com.homecore.smarthome.debug.DebugLogger
import com.homecore.smarthome.entity.DeviceEntry
import com.homecore.smarthome.entity.LegacyKeys
import com.homecore.smarthome.model.BackendType
import com.homecore.smarthome.model.ConnectionState
import com.homecore.smarthome.model.DeviceCommand
import com.homecore.smarthome.model.DeviceType
import com.homecore.smarthome.model.HubConfig
import com.homecore.smarthome.repository.ServerSmartHomeRepository
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The app's [ServerSmartHomeRepository] against the real server module (in-process `testApplication`). */
class ServerClientRepositoryTest {

    private fun ServerHarness.registerPlug() {
        entities.registries.upsertDevice(DeviceEntry(id = "fake:plug", integrationId = "fake", name = "Fake plug", legacyType = "SWITCH", protocol = "WIFI"))
        entities.registries.getOrCreateEntity("switch", "fake", "fake:plug#main", "fake_plug") {
            it.copy(deviceId = "fake:plug", translationKey = LegacyKeys.MAIN)
        }
    }

    @Test
    fun clientSyncsDevicesSendsCommandsAndFollowsChanges() = ServerHarness().use { h ->
        h.registerPlug()
        testApplication {
            application { homecoreModule(h.ctx) }
            val http = createClient { install(WebSockets) }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val config = HubConfig(backend = BackendType.HOMECORE_SERVER, host = "localhost", httpPort = 80, apiToken = h.owner)
            val repo = ServerSmartHomeRepository(scope, DebugLogger(), { config }, http)
            try {
                repo.connect()
                withTimeout(5_000) { repo.connectionState.first { it is ConnectionState.Connected } }
                val plug = withTimeout(5_000) { repo.devices.first { list -> list.any { it.id == "fake:plug" } } }.single { it.id == "fake:plug" }
                assertEquals(DeviceType.SWITCH, plug.type)
                assertEquals(false, plug.isOn)
                assertTrue(repo.entities.value.containsKey("switch.fake_plug"))

                // Command → call_service switch.turn_on on the main entity → state change streams back.
                assertTrue(repo.sendCommand(DeviceCommand("fake:plug", isOn = true)).isSuccess)
                assertEquals(listOf("switch.fake_plug"), h.fakeCalls.single().entityIds)
                withTimeout(5_000) { repo.devices.first { list -> list.any { it.id == "fake:plug" && it.isOn } } }

                // Server-side change without a command.
                h.entities.states.set("switch.fake_plug", "unavailable")
                withTimeout(5_000) { repo.devices.first { list -> list.any { it.id == "fake:plug" && !it.isOnline } } }
                assertTrue(repo.ping().isSuccess)
            } finally {
                repo.disconnect()
                scope.cancel()
            }
        }
    }

    @Test
    fun invalidTokenReportsError() = ServerHarness().use { h ->
        testApplication {
            application { homecoreModule(h.ctx) }
            val http = createClient { install(WebSockets) }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val config = HubConfig(backend = BackendType.HOMECORE_SERVER, host = "localhost", httpPort = 80, apiToken = "wrong")
            val repo = ServerSmartHomeRepository(scope, DebugLogger(), { config }, http, initialBackoffMs = 50, maxBackoffMs = 100)
            try {
                repo.connect()
                // A rejected token is final: the repository stops retrying and reports AuthFailed.
                val state = withTimeout(5_000) { repo.connectionState.first { it == ConnectionState.AuthFailed } }
                assertEquals(ConnectionState.AuthFailed, state)
            } finally {
                repo.disconnect()
                scope.cancel()
            }
        }
    }

    @Test
    fun pairingClaimGivesAWorkingToken() = ServerHarness().use { h ->
        h.registerPlug()
        testApplication {
            application { homecoreModule(h.ctx) }
            val http = createClient { install(WebSockets) }
            val start = client.post("/api/pairing/start") { header(HttpHeaders.Authorization, "Bearer ${h.owner}") }
            val code = Json.parseToJsonElement(start.bodyAsText()).jsonObject["code"]!!.jsonPrimitive.content
            val token = ServerSmartHomeRepository.claimPairingCode(http, "localhost", 80, false, code, "Test phone").getOrThrow()
            assertTrue(ServerSmartHomeRepository.claimPairingCode(http, "localhost", 80, false, code, "Again").isFailure)

            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val config = HubConfig(backend = BackendType.HOMECORE_SERVER, host = "localhost", httpPort = 80, apiToken = token)
            val repo = ServerSmartHomeRepository(scope, DebugLogger(), { config }, http)
            try {
                repo.connect()
                withTimeout(5_000) { repo.devices.first { list -> list.any { it.id == "fake:plug" } } }
            } finally {
                repo.disconnect()
                scope.cancel()
            }
        }
    }
}
