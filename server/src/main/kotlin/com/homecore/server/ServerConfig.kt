package com.homecore.server

import com.homecore.smarthome.automation.HomeLocation
import java.nio.file.Path
import java.nio.file.Paths

/** Runtime settings, read from the environment (`HOMECORE_DATA`, `HOMECORE_HOST`, `HOMECORE_PORT`, `HOMECORE_LOCATION_NAME`, `HOMECORE_MDNS`,
 * `HOMECORE_RECORDER_KEEP_DAYS`, `HOMECORE_PUBLIC_HOST`, `HOMECORE_TRUSTED_PROXIES`, `HOMECORE_LATITUDE`, `HOMECORE_LONGITUDE`,
 * `HOMECORE_ELEVATION`, `HOMECORE_TIME_ZONE`, `HOMECORE_MEDIA_DIR`, `HOMECORE_ALLOW_COMMAND_LINE`). */
data class ServerConfig(
    val dataDir: Path,
    val host: String,
    val port: Int,
    val locationName: String,
    /** Advertise `_homecore._tcp` over mDNS (`HOMECORE_MDNS`, default on; `0`/`false`/`off` disables). */
    val mdns: Boolean = true,
    /** Days of history the recorder keeps (`HOMECORE_RECORDER_KEEP_DAYS`, default 10; `0` disables the recorder). */
    val recorderKeepDays: Int = 10,
    /** Host put into pairing QR payloads (`HOMECORE_PUBLIC_HOST`); null = the host the admin's request used. */
    val publicHost: String? = null,
    /** Proxies whose `X-Forwarded-For` is believed (`HOMECORE_TRUSTED_PROXIES`, comma list of IPs or CIDR ranges). Loopback always is. */
    val trustedProxies: Set<String> = emptySet(),
    /** Default home location for sun triggers and the automation time zone (until changed with `config/core/update`). */
    val location: HomeLocation = HomeLocation(),
    /** Local media folder browsed through the media source (`HOMECORE_MEDIA_DIR`, default `<data>/media`). */
    val mediaDir: Path = dataDir.resolve("media"),
    /** Command-line plugin sensors may run (`HOMECORE_ALLOW_COMMAND_LINE=1`; off by default). */
    val allowCommandLine: Boolean = false,
) {
    val integrationsFile: Path get() = dataDir.resolve("integrations.json")
    val databaseFile: Path get() = dataDir.resolve("homecore.db")

    companion object {
        const val DEFAULT_PORT = 8123

        fun fromEnv(env: Map<String, String> = System.getenv()): ServerConfig = ServerConfig(
            dataDir = Paths.get(env.nonBlank("HOMECORE_DATA") ?: "./data").toAbsolutePath().normalize(),
            host = env.nonBlank("HOMECORE_HOST") ?: "0.0.0.0",
            port = env.nonBlank("HOMECORE_PORT")?.toIntOrNull() ?: DEFAULT_PORT,
            locationName = env.nonBlank("HOMECORE_LOCATION_NAME") ?: "Home",
            mdns = env.nonBlank("HOMECORE_MDNS")?.lowercase() !in setOf("0", "false", "off", "no"),
            recorderKeepDays = env.nonBlank("HOMECORE_RECORDER_KEEP_DAYS")?.toIntOrNull()?.coerceIn(0, 3650) ?: 10,
            publicHost = env.nonBlank("HOMECORE_PUBLIC_HOST"),
            trustedProxies = env.nonBlank("HOMECORE_TRUSTED_PROXIES")
                ?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }
                ?.let { com.homecore.server.api.ClientAddress.validateTrustedProxies(it) }
                .orEmpty(),
            location = HomeLocation(
                latitude = env.nonBlank("HOMECORE_LATITUDE")?.toDoubleOrNull()?.takeIf { it in -90.0..90.0 },
                longitude = env.nonBlank("HOMECORE_LONGITUDE")?.toDoubleOrNull()?.takeIf { it in -180.0..180.0 },
                elevation = env.nonBlank("HOMECORE_ELEVATION")?.toDoubleOrNull() ?: 0.0,
                timeZone = env.nonBlank("HOMECORE_TIME_ZONE"),
            ),
        ).let { c ->
            c.copy(
                mediaDir = env.nonBlank("HOMECORE_MEDIA_DIR")?.let { Paths.get(it).toAbsolutePath().normalize() } ?: c.dataDir.resolve("media"),
                allowCommandLine = env.nonBlank("HOMECORE_ALLOW_COMMAND_LINE")?.lowercase() in setOf("1", "true", "yes", "on"),
            )
        }

        private fun Map<String, String>.nonBlank(key: String): String? = this[key]?.trim()?.takeIf { it.isNotEmpty() }
    }
}
