package com.homecore.server

import com.homecore.server.auth.TokenStore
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
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

private val mainLog = LoggerFactory.getLogger("homecore.server")

fun main() {
    val config = ServerConfig.fromEnv()
    val store = FileKeyValueStore(config.dataDir)
    val tokens = TokenStore(store)

    // The owner token goes to a 0600 file, not to the log; only its SHA-256 stays in tokens. It is echoed to the
    // terminal only when one is attached (never into `docker logs`).
    tokens.bootstrapOwner()?.let { token ->
        val file = writeOwnerToken(config.dataDir, token)
        println("HomeCore owner token written to $file (read it once, then delete the file; the server keeps only its hash).")
        if (System.console() != null) println("Owner token: $token")
    }

    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val http = HttpClient(CIO)
    // Headless: no UI, so notifications are dropped (they are still logged by the hub's DebugLogger).
    val hub = LocalHubRepository(scope, DebugLogger(), HeadlessPreferences(store), http, useEntityLayer = true) { }
    val entities = requireNotNull(hub.entityRuntime) { "The server needs the entity layer" }

    runBlocking {
        val applied = IntegrationsFile.apply(hub, config.integrationsFile)
        mainLog.info("Loaded $applied integration(s) from ${config.integrationsFile}")
        hub.connect()
    }

    val ctx = ServerContext(entities, tokens, config.locationName)
    val server = embeddedServer(Netty, port = config.port, host = config.host) { homecoreModule(ctx) }

    Runtime.getRuntime().addShutdownHook(Thread {
        server.stop(gracePeriodMillis = 1_000L, timeoutMillis = 5_000L)
        runBlocking { hub.disconnect() }
        http.close()
        scope.cancel()
    })

    mainLog.info("HomeCore server ${ctx.version} listening on ${config.host}:${config.port}, data in ${config.dataDir}")
    server.start(wait = true)
}

/** Writes [token] to `<dataDir>/owner_token.txt` with `0600` permissions where POSIX is available. */
internal fun writeOwnerToken(dataDir: Path, token: String): Path {
    val file = dataDir.resolve("owner_token.txt")
    Files.deleteIfExists(file)
    if (file.fileSystem.supportedFileAttributeViews().contains("posix")) {
        Files.createFile(file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
    }
    Files.writeString(file, token + "\n", StandardCharsets.UTF_8)
    return file
}
