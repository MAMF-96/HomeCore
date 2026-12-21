package com.homecore.server

import com.homecore.server.auth.AuthService
import com.homecore.server.auth.SetupCode
import com.homecore.server.auth.TokenStore
import com.homecore.server.storage.writeSecretFile
import com.homecore.server.discovery.MdnsAdvertiser
import com.homecore.server.homekit.HomeKitBridge
import com.homecore.server.recorder.Recorder
import com.homecore.server.config.IntegrationsFile
import com.homecore.server.storage.FileKeyValueStore
import com.homecore.server.storage.HeadlessPreferences
import com.homecore.smarthome.debug.DebugLogger
import com.homecore.smarthome.repository.LocalHubRepository
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path

private val mainLog = LoggerFactory.getLogger("homecore.server")

fun main() {
    val config = ServerConfig.fromEnv()
    // A restore staged through `backup/restore` is applied before anything opens the data directory.
    val restored = com.homecore.server.backup.BackupService.applyPendingRestore(config.dataDir)
    if (restored) mainLog.warn("Applied a staged backup restore; the previous data is kept in .rollback-* inside ${config.dataDir}")
    val store = FileKeyValueStore(config.dataDir)
    val tokens = TokenStore(store)
    val auth = AuthService(store, tokens)
    val repairs = com.homecore.server.system.RepairsRegistry(store)
    if (restored) {
        // Tokens that came with the restored data are not trusted (they may have leaked or been revoked since the backup was
        // taken). Users and passwords stay, so the owner signs in with the password and issues new tokens.
        val before = com.homecore.server.backup.BackupService.rollbackFile(config.dataDir, "server.auth.json")?.let { runCatching { Files.readString(it) }.getOrNull() }
        val revoked = auth.invalidateAllTokens()
        val changes = auth.describeUserChanges(before)
        mainLog.warn("Restore: revoked {} token(s); {} user change(s) compared with the data before the restore", revoked, changes.size)
        repairs.raise(com.homecore.server.system.RepairIssue(
            "restore_tokens_revoked", "warning", "restore_tokens_revoked", detail = (listOf("$revoked token(s) revoked: sign in again and pair devices anew") + changes).joinToString("; ").take(900),
        ))
        // The owner token file is regenerated (the restored hash is gone with the other tokens).
        tokens.bootstrapOwner()?.let { token ->
            val file = writeOwnerToken(config.dataDir, token)
            println("HomeCore owner token written to $file after the restore (read it once, then delete the file).")
        }
    }
    val identity = com.homecore.server.auth.ServerIdentity.load(config.dataDir.resolve(com.homecore.server.backup.BackupService.IDENTITY_FILE))

    // Onboarding: until the first user exists, a one-time setup code is issued. It goes to a 0600 file (its path is
    // printed); the code itself is echoed only to an attached terminal, never into `docker logs`. The file is deleted
    // once the owner is created. Once onboarded, a leftover file is removed and no code is issued.
    val setupCode = if (auth.hasUsers()) {
        Files.deleteIfExists(config.dataDir.resolve(SetupCode.FILE_NAME))
        null
    } else {
        SetupCode.issue(config.dataDir.resolve(SetupCode.FILE_NAME)).also { issued ->
            println("HomeCore setup code written to ${issued.setup.file} (onboard with it; the file is deleted afterwards).")
            if (System.console() != null) println("Setup code: ${issued.code}")
        }.setup
    }
    // The owner token (legacy, M0.3) goes to a 0600 file too; only its SHA-256 stays in tokens. It is a Bearer
    // credential accepted for onboarding as well. Created only while no user exists.
    if (!auth.hasUsers()) tokens.bootstrapOwner()?.let { token ->
        val file = writeOwnerToken(config.dataDir, token)
        println("HomeCore owner token written to $file (read it once, then delete the file; the server keeps only its hash).")
        if (System.console() != null) println("Owner token: $token")
    }

    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val http = HttpClient(CIO)
    // Headless: no UI, so notifications are dropped (they are still logged by the hub's DebugLogger).
    val hub = LocalHubRepository(scope, DebugLogger(), HeadlessPreferences(store), http, useEntityLayer = true, automationLocation = config.location) { }
    val entities = requireNotNull(hub.entityRuntime) { "The server needs the entity layer" }

    // Started before the hub connects, so the first states of every integration are recorded.
    val recorder = if (config.recorderKeepDays > 0) {
        try {
            Recorder(config.databaseFile, keepDays = config.recorderKeepDays).also { it.start(scope, entities.bus.events) }
        } catch (e: Exception) {
            mainLog.error("Recorder disabled: could not open ${config.databaseFile}", e)
            null
        }
    } else {
        null
    }

    val automation = hub.automationSystem
    val notifyTargets = automation?.let { sys ->
        com.homecore.server.notify.NotifyService(sys.notifications, store, http) { mainLog.warn(it) }.also { it.start() }
    }
    val mobile = automation?.let { sys -> com.homecore.server.notify.MobileService(sys.notifications, sys.presence, store).also { it.start() } }
    val statistics = recorder?.let { rec -> com.homecore.server.recorder.Statistics(rec).also { it.start(scope) } }
    val backups = com.homecore.server.backup.BackupService(config.dataDir, SERVER_VERSION, databaseFile = config.databaseFile.takeIf { recorder != null }, store = store,
        onScheduleResult = { problem ->
            if (problem == null) repairs.clear("scheduled_backup_failed")
            else repairs.raise(com.homecore.server.system.RepairIssue("scheduled_backup_failed", "error", "scheduled_backup_failed", detail = problem))
        })
        .also { it.start(scope) }
    val updates = com.homecore.server.system.UpdateChecker(entities, store, http, SERVER_VERSION).also { it.start(scope) }
    val energy = com.homecore.server.system.EnergyStore(store)
    val dashboards = com.homecore.smarthome.dashboard.DashboardStore(store) { mainLog.warn(it) }

    runBlocking {
        val applied = IntegrationsFile.apply(hub, config.integrationsFile)
        mainLog.info("Loaded $applied integration(s) from ${config.integrationsFile}")
        hub.connect()
    }

    // Off until an admin enables it (`homekit/configure`); a failed start is logged, not fatal.
    val homekit = runCatching { HomeKitBridge(config.dataDir.resolve("homekit.json"), entities, scope, mdnsEnabled = config.mdns) }
        .onFailure { mainLog.error("HomeKit bridge unavailable: ${it.javaClass.simpleName}") }
        .getOrNull()
    homekit?.let { bridge ->
        runCatching { runBlocking { bridge.startIfEnabled() } }.onFailure { mainLog.error("HomeKit bridge did not start: ${it.javaClass.simpleName}") }
    }

    val media = com.homecore.server.media.MediaService(config.mediaDir)
    val plugins = automation?.let { sys ->
        com.homecore.server.plugins.PluginService(store, sys, dashboards, allowCommandLine = config.allowCommandLine) { mainLog.warn(it) }
    }
    val wyoming = automation?.let { com.homecore.server.assist.WyomingWiring(it.assist).also { w -> w.start(scope) } }

    val ctx = ServerContext(
        entities, auth, config.locationName,
        recorder = recorder, hub = hub, automation = hub.automationSystem, port = config.port, publicHost = config.publicHost,
        trustedProxies = config.trustedProxies, setupCode = setupCode, homekit = homekit,
        dashboards = dashboards,
        plugins = plugins, media = media, store = store, allowCommandLine = config.allowCommandLine,
        backups = backups, statistics = statistics, notifyTargets = notifyTargets, mobile = mobile, updates = updates,
        repairs = repairs, energy = energy, identity = identity,
        // A staged restore is applied when the process starts again: exit and let Docker/systemd restart it. Exit code 3, not 0:
        // `Restart=on-failure` (systemd) restarts on it as well as `Restart=always` does, and Docker's restart policies do too.
        restart = { mainLog.warn("Restarting to apply a restore"); Runtime.getRuntime().exit(RESTART_EXIT_CODE) },
    )
    com.homecore.server.assist.SpeechService.install(ctx)
    plugins?.let { p -> runBlocking { p.start(scope) } }
    val server = embeddedServer(Netty, port = config.port, host = config.host) { homecoreModule(ctx) }
    val mdns = if (config.mdns) MdnsAdvertiser(config.locationName, config.port, ctx.version).also { it.startAsync() } else null

    Runtime.getRuntime().addShutdownHook(Thread {
        mdns?.close()
        server.stop(gracePeriodMillis = 1_000L, timeoutMillis = 5_000L)
        runBlocking { recorder?.flush() }
        recorder?.close()
        runBlocking { homekit?.stop() }
        plugins?.stop()
        wyoming?.stop()
        runBlocking { hub.disconnect() }
        http.close()
        scope.cancel()
    })

    mainLog.info("HomeCore server ${ctx.version} listening on ${config.host}:${config.port}, data in ${config.dataDir}")
    server.start(wait = true)
}

/** Exit status of the process when it stops itself to apply a restore (a supervisor restarts the server on it). */
const val RESTART_EXIT_CODE = 3

/** Writes [token] to `<dataDir>/owner_token.txt` with `0600` permissions where POSIX is available. */
internal fun writeOwnerToken(dataDir: Path, token: String): Path {
    val file = dataDir.resolve("owner_token.txt")
    writeSecretFile(file, token)
    return file
}

