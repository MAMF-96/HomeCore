package com.homecore.smarthome.system

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** One way to reach the server: the LAN address (`internal`) or a public one behind a reverse proxy or VPN (`external`). */
@Serializable
data class ServerEndpoint(
    val host: String,
    val port: Int,
    @SerialName("use_tls") val useTls: Boolean = false,
    val kind: String = KIND_INTERNAL,
    /** Wi-Fi names that mean "at home": an internal endpoint is tried first only on one of them. Empty = always try internal first. */
    val ssids: List<String> = emptyList(),
) {
    val isInternal: Boolean get() = kind == KIND_INTERNAL
    val baseUrl: String get() = "${if (useTls) "https" else "http"}://${if (':' in host) "[$host]" else host}:$port"

    companion object {
        const val KIND_INTERNAL = "internal"
        const val KIND_EXTERNAL = "external"

        /** `https://home.example.com`, `http://192.168.1.5:8123` or `host:port`; null when it is not a plausible address. Default port 443 / 8123. */
        fun parse(text: String, kind: String = KIND_INTERNAL, ssids: List<String> = emptyList()): ServerEndpoint? {
            var rest = text.trim()
            if (rest.isEmpty() || rest.length > 255) return null
            var tls = false
            var explicitScheme = false
            for ((prefix, isTls) in listOf("https://" to true, "http://" to false, "wss://" to true, "ws://" to false)) {
                if (rest.startsWith(prefix, ignoreCase = true)) { tls = isTls; explicitScheme = true; rest = rest.substring(prefix.length); break }
            }
            rest = rest.substringBefore('/').substringBefore('?')
            if (rest.isEmpty() || '@' in rest || ' ' in rest) return null
            val host: String
            var port: Int? = null
            if (rest.startsWith("[")) {
                val end = rest.indexOf(']')
                if (end < 0) return null
                host = rest.substring(1, end)
                rest.substring(end + 1).removePrefix(":").takeIf { it.isNotEmpty() }?.let { port = it.toIntOrNull() ?: return null }
            } else if (rest.count { it == ':' } == 1) {
                host = rest.substringBefore(':')
                port = rest.substringAfter(':').toIntOrNull() ?: return null
            } else host = rest
            if (host.isEmpty() || port?.let { it !in 1..65535 } == true) return null
            if (!Regex("[A-Za-z0-9.:\\-]+").matches(host)) return null
            if (!explicitScheme && kind == KIND_EXTERNAL) tls = true
            // A public address is never reached in clear text: the token and every command would cross the internet unprotected.
            if (kind == KIND_EXTERNAL && !tls) return null
            return ServerEndpoint(host, port ?: if (tls) 443 else 8123, tls, kind, ssids)
        }
    }
}

/**
 * Picks the server address to connect to. Candidates are probed in order and the first one that passes wins (the probe
 * must prove the address is the paired server, not merely that something answers). An external address without TLS is
 * never a candidate; an internal address that lists Wi-Fi names is skipped when the current Wi-Fi is known and is not one of
 * them. Internal addresses come first when [currentSsid] is one of their names (or they name none), otherwise the external
 * ones. When nothing passes, the last verified endpoint is kept (null when there is none: the address in use stays as it is).
 */
object EndpointSelector {
    fun order(endpoints: List<ServerEndpoint>, currentSsid: String?): List<ServerEndpoint> {
        val internal = endpoints.filter { it.isInternal }
        val external = endpoints.filter { !it.isInternal && it.useTls }
        // With the Wi-Fi name known, an internal address that names Wi-Fis is only tried on one of them; with it unknown
        // (no detection on this platform) every internal address is tried, each one still has to prove its identity.
        val atHome = internal.filter { e -> e.ssids.isEmpty() || currentSsid == null || e.ssids.any { it.equals(currentSsid, ignoreCase = true) } }
        return atHome + external
    }

    suspend fun choose(
        endpoints: List<ServerEndpoint>,
        currentSsid: String?,
        lastGood: ServerEndpoint? = null,
        probe: suspend (ServerEndpoint) -> Boolean,
    ): ServerEndpoint? {
        val candidates = order(endpoints, currentSsid)
        for (e in candidates) if (runCatching { probe(e) }.getOrDefault(false)) return e
        return lastGood?.takeIf { it in candidates }
    }
}
