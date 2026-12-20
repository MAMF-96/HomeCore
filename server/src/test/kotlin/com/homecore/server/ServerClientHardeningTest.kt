package com.homecore.server

import com.homecore.server.auth.AuthService
import com.homecore.smarthome.debug.DebugLogger
import com.homecore.smarthome.model.BackendType
import com.homecore.smarthome.model.ConnectionState
import com.homecore.smarthome.model.HubConfig
import com.homecore.smarthome.repository.ServerSmartHomeRepository
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.server.application.install
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.ktor.server.websocket.WebSockets as ServerWebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Item 7: the app's repository gives up on a revoked token and turns timeouts into failures. */
class ServerClientHardeningTest {

    @Test
    fun aRevokedTokenStopsTheRetriesAndReportsAuthFailed() = ServerHarness().use { h ->
        val token = h.auth.createLongLivedToken(AuthService.LEGACY_OWNER, "phone")
        val tokenId = h.auth.listTokens(AuthService.LEGACY_OWNER).single { it.name == "phone" }.id
        h.auth.revokeToken(AuthService.LEGACY_OWNER, tokenId)
        testApplication {
            application { homecoreModule(h.ctx) }
            val http = createClient { install(WebSockets) }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val config = HubConfig(backend = BackendType.HOMECORE_SERVER, host = "localhost", httpPort = 80, apiToken = token)
            val repo = ServerSmartHomeRepository(scope, DebugLogger(), { config }, http)
            try {
                repo.connect()
                withTimeout(5_000) { repo.connectionState.first { it == ConnectionState.AuthFailed } }
                // No retry: the state stays put well after the first back-off (1 s).
                delay(1_500)
                assertEquals(ConnectionState.AuthFailed, repo.connectionState.value)
            } finally {
                repo.disconnect()
                scope.cancel()
            }
        }
    }

    @Test
    fun anUnansweredRequestIsAFailureAndTheSessionSurvivesIt() = testApplication {
        application {
            this.install(ServerWebSockets)
            routing {
                // Authenticates, then never answers a request.
                webSocket("/api/websocket") {
                    send(Frame.Text("""{"type":"auth_required"}"""))
                    for (frame in incoming) {
                        val text = (frame as? Frame.Text)?.readText() ?: continue
                        if ("\"auth\"" in text) send(Frame.Text("""{"type":"auth_ok","ha_version":"test"}"""))
                    }
                }
            }
        }
        val http = createClient { install(WebSockets) }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val config = HubConfig(backend = BackendType.HOMECORE_SERVER, host = "localhost", httpPort = 80, apiToken = "anything")
        val repo = ServerSmartHomeRepository(scope, DebugLogger(), { config }, http, requestTimeoutMs = 300)
        try {
            repo.connect()
            // The initial sync times out: an error state, not a crash of the session.
            withTimeout(5_000) { repo.connectionState.first { it is ConnectionState.Error } }

            val refresh = repo.refresh()
            assertTrue(refresh.isFailure, "a timed-out request is a failure, not a cancellation")
            assertTrue(repo.ping().isFailure)
            assertTrue(scope.isActive, "the caller was not cancelled")
        } finally {
            repo.disconnect()
            scope.cancel()
        }
    }
}
