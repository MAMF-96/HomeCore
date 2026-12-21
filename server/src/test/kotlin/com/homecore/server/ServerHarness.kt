package com.homecore.server

import com.homecore.server.auth.AuthService
import com.homecore.server.auth.SetupCode
import com.homecore.server.auth.TokenStore
import com.homecore.server.recorder.Recorder
import kotlin.time.Duration.Companion.milliseconds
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

/** The setup code the harness onboards with (tests post it as `setup_code`). */
const val TEST_SETUP_CODE = "ABCD-EFGH-JKMN"

/**
 * A headless hub on the entity layer with an in-memory store, one entity (`switch.fake_plug`) and a fake
 * integration: a `switch.turn_on` service handler that records its calls and switches the entity on.
 *
 * The knobs exist for the hardening tests: [accessTokenTtl] and [recheckMillis] make expiry observable, [trustedProxies]
 * enables `X-Forwarded-For`, and [maxRows] makes the history row cap reachable.
 */
class ServerHarness(
    setupCodeText: String = TEST_SETUP_CODE,
    accessTokenTtl: java.time.Duration = java.time.Duration.ofMinutes(30),
    recheckMillis: Long = 60_000,
    trustedProxies: Set<String> = emptySet(),
    maxRows: Int = com.homecore.server.recorder.HistoryLimits.MAX_ROWS,
) : AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val http = HttpClient(CIO)
    private val store = InMemoryKeyValueStore()
    val hub = LocalHubRepository(scope, DebugLogger(), HeadlessPreferences(store), http, useEntityLayer = true) {}
    val entities = requireNotNull(hub.entityRuntime)
    val tokens = TokenStore(store)
    val owner: String = requireNotNull(tokens.bootstrapOwner())
    val auth = AuthService(store, tokens, accessTokenTtl = accessTokenTtl)
    val dbDir: java.nio.file.Path = java.nio.file.Files.createTempDirectory("homecore-test")
    val setupFile: java.nio.file.Path = dbDir.resolve(SetupCode.FILE_NAME)
    val recorder = Recorder(dbDir.resolve("homecore.db"), commitInterval = 50.milliseconds, maxRows = maxRows).also { it.start(scope, entities.bus.events) }
    val restarts = java.util.concurrent.atomic.AtomicInteger()
    val automation = requireNotNull(hub.automationSystem)
    val backups = com.homecore.server.backup.BackupService(dbDir, "test", databaseFile = dbDir.resolve("homecore.db"), store = store, pbkdf2Iterations = 1_000)
    val statistics = com.homecore.server.recorder.Statistics(recorder)
    val notifyTargets = com.homecore.server.notify.NotifyService(automation.notifications, store, http).also { it.start() }
    val mobile = com.homecore.server.notify.MobileService(automation.notifications, automation.presence, store).also { it.start() }
    val dashboardStore = com.homecore.smarthome.dashboard.DashboardStore(store)
    val mediaDir: java.nio.file.Path = dbDir.resolve("media")
    val media = com.homecore.server.media.MediaService(mediaDir)
    val plugins = com.homecore.server.plugins.PluginService(store, automation, dashboardStore)
    val ctx = ServerContext(
        entities, auth, locationName = "Test home", recorder = recorder, hub = hub, port = 8123,
        trustedProxies = trustedProxies, setupCode = SetupCode.of(setupCodeText, setupFile), sessionRecheckMillis = recheckMillis,
        dashboards = dashboardStore, plugins = plugins, media = media, store = store,
        backups = backups, statistics = statistics, notifyTargets = notifyTargets, mobile = mobile,
        energy = com.homecore.server.system.EnergyStore(store), restart = { restarts.incrementAndGet() },
    )
    val fakeCalls = mutableListOf<ServiceCall>()

    init {
        entities.states.set("switch.fake_plug", "off", buildJsonObject { put("friendly_name", "Fake plug") })
        entities.services.register("switch", "turn_on", ServiceHandler { call ->
            fakeCalls += call
            call.entityIds.forEach { entities.states.set(it, "on") }
        })
    }

    override fun close() {
        recorder.close()
        scope.cancel()
        dbDir.toFile().deleteRecursively()
        http.close()
    }
}
