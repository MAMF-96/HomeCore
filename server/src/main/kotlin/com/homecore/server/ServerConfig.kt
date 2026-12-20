package com.homecore.server

import java.nio.file.Path
import java.nio.file.Paths

/** Runtime settings, read from the environment (`HOMECORE_DATA`, `HOMECORE_HOST`, `HOMECORE_PORT`, `HOMECORE_LOCATION_NAME`). */
data class ServerConfig(
    val dataDir: Path,
    val host: String,
    val port: Int,
    val locationName: String,
) {
    val integrationsFile: Path get() = dataDir.resolve("integrations.json")

    companion object {
        const val DEFAULT_PORT = 8123

        fun fromEnv(env: Map<String, String> = System.getenv()): ServerConfig = ServerConfig(
            dataDir = Paths.get(env.nonBlank("HOMECORE_DATA") ?: "./data").toAbsolutePath().normalize(),
            host = env.nonBlank("HOMECORE_HOST") ?: "0.0.0.0",
            port = env.nonBlank("HOMECORE_PORT")?.toIntOrNull() ?: DEFAULT_PORT,
            locationName = env.nonBlank("HOMECORE_LOCATION_NAME") ?: "Home",
        )

        private fun Map<String, String>.nonBlank(key: String): String? = this[key]?.trim()?.takeIf { it.isNotEmpty() }
    }
}
