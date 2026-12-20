package com.homecore.smarthome.integration.discovery

import com.homecore.smarthome.integration.arr
import com.homecore.smarthome.integration.net.NetHttp
import com.homecore.smarthome.integration.net.UdpReply
import com.homecore.smarthome.integration.net.udpExchange
import com.homecore.smarthome.integration.obj
import com.homecore.smarthome.integration.sonos.SonosProtocol
import com.homecore.smarthome.integration.str
import com.homecore.smarthome.integration.int
import com.homecore.smarthome.model.IntegrationKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

/** A Hue bridge, Cast device or Sonos speaker seen on the LAN. [id] is stable (`hue://<bridge id>`, `cast://<uuid>`, `sonos://<uuid>`). */
data class FoundNetworkDevice(
    val id: String,
    val kind: IntegrationKind,
    val host: String,
    val port: Int,
    val label: String,
    val detail: String,
    /** Hue bridge id / Cast id / Sonos UUID. */
    val uniqueId: String? = null,
    val model: String? = null,
)

/** mDNS + SSDP discovery of Hue, Cast and Sonos. Every probe is time-boxed; failures yield an empty list for that probe. */
object NativeDiscovery {
    const val HUE_TYPE = "_hue._tcp.local"
    const val CAST_TYPE = "_googlecast._tcp.local"
    private val json = Json { ignoreUnknownKeys = true }
    private const val MAX_SONOS = 32
    private const val DESCRIPTION_BUDGET_MS = 6_000L

    /** A name from the network (mDNS TXT, UPnP): control characters removed, capped, so it is safe in notifications and lists. */
    fun sanitizeName(raw: String?, max: Int = 48): String =
        (raw ?: "").map { if (it.isISOControl() || it == '\u2028' || it == '\u2029' || it in '\u202A'..'\u202E' || it in '\u2066'..'\u2069') ' ' else it }
            .joinToString("").replace(Regex("\\s+"), " ").trim().take(max)

    fun hueFrom(s: MdnsService): FoundNetworkDevice? {
        val host = s.host ?: return null
        val id = s.txt["bridgeid"]?.uppercase()?.filter { it.isLetterOrDigit() }?.take(32)?.ifBlank { null }
        return FoundNetworkDevice("hue://${id ?: host}", IntegrationKind.HUE, host, s.port ?: 443, "Hue Bridge" + (id?.takeLast(6)?.let { " $it" } ?: ""), "Philips Hue · $host", id, s.txt["modelid"]?.let { sanitizeName(it) })
    }

    fun castFrom(s: MdnsService): FoundNetworkDevice? {
        val host = s.host ?: return null
        val id = s.txt["id"]?.let { sanitizeName(it, 64) }?.ifBlank { null }
        val name = sanitizeName(s.txt["fn"]).ifBlank { null } ?: sanitizeName(s.instance).ifBlank { host }
        val model = s.txt["md"]?.let { sanitizeName(it) }?.ifBlank { null }
        return FoundNetworkDevice("cast://${id ?: host}", IntegrationKind.CAST, host, s.port ?: 8009, name, "${model ?: "Google Cast"} · $host", id, model)
    }

    /** `https://discovery.meethue.com` answer: `[{"id":"…","internalipaddress":"…","port":443}]`. */
    fun parseMeetHue(body: String): List<FoundNetworkDevice> {
        val arr = try { json.parseToJsonElement(body) as? JsonArray } catch (e: Exception) { null } ?: return emptyList()
        return arr.filterIsInstance<JsonObject>().mapNotNull { o ->
            val ip = o.str("internalipaddress") ?: return@mapNotNull null
            if (!isPrivateIpv4(ip)) return@mapNotNull null
            val id = o.str("id")?.uppercase()
            FoundNetworkDevice("hue://${id ?: ip}", IntegrationKind.HUE, ip, o.int("port") ?: 443, "Hue Bridge" + (id?.takeLast(6)?.let { " $it" } ?: ""), "Philips Hue · $ip", id)
        }
    }

    /** SSDP reply of a Hue bridge (`hue-bridgeid` header or `IpBridge` server string). */
    fun hueFromSsdp(reply: UdpReply): FoundNetworkDevice? {
        val text = reply.data.decodeToString()
        val lines = text.lineSequence().map { it.trim() }.toList()
        val bridgeId = lines.firstOrNull { it.startsWith("hue-bridgeid:", true) }?.substringAfter(':')?.trim()?.uppercase()
        val isHue = bridgeId != null || lines.any { it.startsWith("SERVER:", true) && it.contains("IpBridge", true) }
        if (!isHue) return null
        return FoundNetworkDevice("hue://${bridgeId ?: reply.host}", IntegrationKind.HUE, reply.host, 443, "Hue Bridge" + (bridgeId?.takeLast(6)?.let { " $it" } ?: ""), "Philips Hue · ${reply.host}", bridgeId)
    }

    fun isPrivateIpv4(ip: String): Boolean {
        val p = ip.split('.').mapNotNull { it.toIntOrNull() }
        if (p.size != 4 || p.any { it !in 0..255 }) return false
        return p[0] == 10 || (p[0] == 172 && p[1] in 16..31) || (p[0] == 192 && p[1] == 168) || (p[0] == 169 && p[1] == 254)
    }

    /**
     * Finds Hue bridges, Cast devices and Sonos speakers. [http] is used for the Sonos device description and, when [cloudFallback],
     * for the meethue.com lookup of Hue bridges (it sends nothing about the home except the public IP the request comes from).
     */
    suspend fun discover(
        http: NetHttp,
        windowMs: Long = 2_500,
        /** Ask meethue.com for Hue bridges when none answered locally: only for scans the user started (it reveals the public IP). */
        cloudFallback: Boolean = false,
        exchange: suspend (ByteArray, String, Int, Long) -> List<UdpReply> = { p, h, port, w -> udpExchange(p, h, port, w) },
    ): List<FoundNetworkDevice> = coroutineScope {
        val mdns = async { try { Mdns.browse(listOf(HUE_TYPE, CAST_TYPE), windowMs, exchange) } catch (e: CancellationException) { throw e } catch (e: Exception) { emptyMap() } }
        val ssdpSonos = async { try { exchange(SonosProtocol.msearch().encodeToByteArray(), "239.255.255.250", 1900, windowMs) } catch (e: CancellationException) { throw e } catch (e: Exception) { emptyList() } }
        val ssdpHue = async { try { exchange(SonosProtocol.msearch("urn:schemas-upnp-org:device:basic:1").encodeToByteArray(), "239.255.255.250", 1900, windowMs).mapNotNull { hueFromSsdp(it) } } catch (e: CancellationException) { throw e } catch (e: Exception) { emptyList() } }
        val found = LinkedHashMap<String, FoundNetworkDevice>()
        val m = mdns.await()
        m[HUE_TYPE].orEmpty().mapNotNull(::hueFrom).forEach { found[it.id] = it }
        ssdpHue.await().forEach { if (found.values.none { f -> f.host == it.host }) found[it.id] = it }
        m[CAST_TYPE].orEmpty().mapNotNull(::castFrom).forEach { found[it.id] = it }
        // Speakers answer SSDP with their own address: the reply's sender must be the host the LOCATION points at.
        val hits = ssdpSonos.await().mapNotNull { r -> SonosProtocol.parseSsdp(r.data.decodeToString())?.takeIf { it.host == r.host } }
            .distinctBy { it.host }.take(MAX_SONOS)
        // All descriptions are fetched at once under a single time box (one slow speaker cannot stall the rest).
        val described = try {
            withTimeoutOrNull(DESCRIPTION_BUDGET_MS) {
                hits.map { hit -> async { try { com.homecore.smarthome.integration.sonos.SonosClient(http, hit.host).description() } catch (e: CancellationException) { throw e } catch (e: Exception) { null } } }.awaitAll()
            }
        } catch (e: CancellationException) { throw e }
        for ((i, hit) in hits.withIndex()) {
            val desc = described?.getOrNull(i)
            val name = sanitizeName(desc?.roomName ?: desc?.friendlyName).ifBlank { "Sonos ${hit.host}" }
            val uuid = (desc?.uuid ?: hit.uuid)?.let { sanitizeName(it, 64) }?.ifBlank { null }
            val model = desc?.modelName?.let { sanitizeName(it) }?.ifBlank { null }
            found["sonos://${uuid ?: hit.host}"] = FoundNetworkDevice("sonos://${uuid ?: hit.host}", IntegrationKind.SONOS, hit.host, 1400, name, "${model ?: "Sonos"} · ${hit.host}", uuid, model)
        }
        if (cloudFallback && found.values.none { it.kind == IntegrationKind.HUE }) {
            try {
                val r = http.request("GET", "https://discovery.meethue.com", timeoutMs = 4_000, maxBytes = 64_000)
                if (r.ok) parseMeetHue(r.body).forEach { found[it.id] = it }
            } catch (e: CancellationException) { throw e } catch (e: Exception) { }
        }
        found.values.toList()
    }
}
