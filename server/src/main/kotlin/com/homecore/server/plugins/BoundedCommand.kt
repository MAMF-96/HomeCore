package com.homecore.server.plugins

import com.homecore.smarthome.plugins.PluginException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** Longest a command-line sensor may run before it is killed. */
internal const val COMMAND_TIMEOUT_MS = 15_000L

/** The only environment variables a command-line sensor sees (no tokens, no HomeCore settings). */
internal val COMMAND_ENVIRONMENT = setOf("PATH", "LANG")

/**
 * Runs [argv] with a clean environment ([COMMAND_ENVIRONMENT] only), reads at most [maxBytes] of its output while it
 * runs, and kills it when it has not finished after [timeoutMs]. The output is read on its own thread, so a command
 * that writes a lot, or never ends, cannot hold the caller. Failures are [PluginException]s with a generic message.
 */
internal suspend fun runBoundedCommand(argv: List<String>, timeoutMs: Long = COMMAND_TIMEOUT_MS, maxBytes: Int = PluginService.MAX_REST_BYTES): String =
    withContext(Dispatchers.IO) {
        if (argv.isEmpty()) throw PluginException("invalid_format", "The command is empty")
        val builder = ProcessBuilder(argv).redirectErrorStream(true)
        builder.environment().keys.retainAll(COMMAND_ENVIRONMENT)
        val proc = builder.start()
        try {
            proc.outputStream.close()
            val output = CompletableFuture.supplyAsync {
                val head = proc.inputStream.readNBytes(maxBytes)
                // Drain the rest so the command never blocks on a full pipe; only the head is kept.
                proc.inputStream.transferTo(java.io.OutputStream.nullOutputStream())
                head
            }
            if (!proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) throw PluginException("timeout", "The command did not finish in time")
            val bytes = runCatching { output.get(2, TimeUnit.SECONDS) }.getOrElse { throw PluginException("timeout", "The command did not finish in time") }
            String(bytes)
        } finally {
            if (proc.isAlive) proc.destroyForcibly()
        }
    }
