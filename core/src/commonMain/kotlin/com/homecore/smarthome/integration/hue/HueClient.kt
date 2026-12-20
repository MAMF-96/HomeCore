package com.homecore.smarthome.integration.hue

import com.homecore.smarthome.integration.net.HttpReply
import com.homecore.smarthome.integration.net.NetHttp
import com.homecore.smarthome.integration.net.NetHttpException
import com.homecore.smarthome.integration.net.TlsPinPolicy
import com.homecore.smarthome.integration.net.insecureTestAllowed
import com.homecore.smarthome.integration.net.pinnedNetHttp
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject

/** The link button was not pressed within the pairing window. */
class HueLinkButtonException : Exception("Press the link button on the Hue bridge, then try again")

/** The bridge refused the application key (revoked or wrong). */
class HueUnauthorizedException : Exception("The Hue bridge rejected the app key: pair again")

/**
 * CLIP v2 calls to one bridge. [scheme] is `https` (the only thing real bridges answer on for CLIP v2); `http` exists for the
 * simulator behind a test flag. The app key is sent in the `hue-application-key` header and never logged.
 */
class HueClient(
    private val http: NetHttp,
    private val host: String,
    private val port: Int = 443,
    private val scheme: String = "https",
    private val appKey: String? = null,
) {
    private val base: String get() = "$scheme://$host" + if ((scheme == "https" && port == 443) || (scheme == "http" && port == 80)) "" else ":$port"

    private fun auth(): Map<String, String> = appKey?.let { mapOf("hue-application-key" to it) }.orEmpty()

    /** `GET /api/config`: public bridge information. */
    suspend fun bridgeInfo(): HueProtocol.BridgeInfo {
        val r = http.request("GET", "$base/api/config", timeoutMs = 6_000, maxBytes = 64_000)
        if (!r.ok) throw HueException("Not a Hue bridge (HTTP ${r.status})")
        return HueProtocol.parseBridgeConfig(r.body)
    }

    /** One pairing attempt (`POST /api`). */
    suspend fun pairOnce(): HueProtocol.Pairing {
        val r = http.request("POST", "$base/api", mapOf("Content-Type" to "application/json"), HueProtocol.pairingRequest(), timeoutMs = 8_000, maxBytes = 16_000)
        if (!r.ok) throw HueException("The bridge answered HTTP ${r.status}")
        return HueProtocol.parsePairing(r.body)
    }

    suspend fun resources(): List<JsonObject> = HueProtocol.parseResources(check(http.request("GET", "$base/clip/v2/resource", auth(), timeoutMs = 15_000, maxBytes = 4_000_000)).body)

    /** `PUT /clip/v2/resource/{type}/{id}`. */
    suspend fun put(type: String, id: String, body: JsonObject) {
        require(HueProtocol.isSafeId(id) && type.all { it.isLetterOrDigit() || it == '_' }) { "Bad Hue resource id" }
        val r = check(http.request("PUT", base + HueProtocol.resourcePath(type, id), auth() + mapOf("Content-Type" to "application/json"), body.toString(), timeoutMs = 8_000, maxBytes = 64_000))
        HueProtocol.parseResources(r.body) // raises the bridge's own error text
    }

    /** `GET /eventstream/clip/v2`: calls [onData] with every `data:` payload until the stream ends. */
    suspend fun events(onOpen: () -> Unit, onData: suspend (String) -> Unit) {
        http.streamLines("$base/eventstream/clip/v2", auth() + mapOf("Accept" to "text/event-stream", "Cache-Control" to "no-cache"), onOpen = onOpen) { line ->
            if (line.startsWith("data:")) onData(line.removePrefix("data:").trim())
        }
    }

    private fun check(r: HttpReply): HttpReply {
        if (r.status == 401 || r.status == 403) throw HueUnauthorizedException()
        if (!r.ok) throw HueException("The bridge answered HTTP ${r.status}")
        return r
    }
}

/** Outcome of [HuePairing.pair]: store [appKey] in the integration's password, [fingerprint] in `options["fingerprint"]`. */
class HuePairResult(val appKey: String, val fingerprint: String?, val bridgeId: String, val name: String)

object HuePairing {
    /**
     * Link-button pairing: reads the bridge info (pinning the certificate on first use), then asks for an app key every
     * [pollMs] until the button is pressed or [timeoutMs] passes ([HueLinkButtonException]). [onWaiting] runs each time the
     * bridge says the button was not pressed.
     */
    suspend fun pair(
        host: String, port: Int = 443, scheme: String = "https",
        timeoutMs: Long = 30_000, pollMs: Long = 2_000,
        onWaiting: () -> Unit = {},
        httpFactory: (TlsPinPolicy) -> NetHttp = ::pinnedNetHttp,
        allowInsecure: Boolean = insecureTestAllowed(),
    ): HuePairResult {
        if (scheme != "https" && !allowInsecure) throw HueException("Plain http bridges are only allowed in test builds")
        // The first handshake locks the certificate; any other certificate during the link-button wait is rejected by the policy.
        val policy = TlsPinPolicy(expected = null, trustOnFirstUse = true)
        val http = httpFactory(policy)
        try {
            val client = HueClient(http, host, port, scheme)
            val info = client.bridgeInfo()
            var waited = 0L
            while (true) {
                when (val p = client.pairOnce()) {
                    is HueProtocol.Pairing.Success -> return HuePairResult(p.appKey, policy.observed, info.bridgeId, info.name)
                    HueProtocol.Pairing.LinkButtonNotPressed -> {
                        onWaiting()
                        if (waited >= timeoutMs) throw HueLinkButtonException()
                        delay(pollMs); waited += pollMs
                    }
                    is HueProtocol.Pairing.Failed -> throw HueException(p.message)
                }
            }
        } finally {
            http.close()
        }
    }
}
