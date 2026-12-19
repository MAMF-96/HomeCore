package com.homecore.smarthome.integration

import com.homecore.smarthome.integration.camera.runCatchingCancellable
import com.homecore.smarthome.integration.mqtt.parseJsonOrNull
import com.homecore.smarthome.model.DEFAULT_ONVIF_PATH
import com.homecore.smarthome.model.DeviceType
import com.homecore.smarthome.model.DiscoveredDevice
import com.homecore.smarthome.model.IntegrationKind
import com.homecore.smarthome.model.Protocol
import io.ktor.client.HttpClient
import io.ktor.client.plugins.timeout
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
import com.homecore.smarthome.integration.net.TcpConnector
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import com.homecore.smarthome.integration.camera.discoverOnvifCameras
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Finds Shelly, Tasmota and ESPHome devices, MQTT brokers and IP cameras on the local /24 by probing
 * their well-known endpoints (no mDNS permission needed), plus ONVIF WS-Discovery for cameras.
 * Every hit is offered for one-tap pairing.
 */
class LanScanner(private val http: HttpClient, private val onvifDiscovery: Boolean = true) {

    fun scan(subnets: Collection<String>, extraHosts: Collection<String> = emptyList()): Flow<DiscoveredDevice> = channelFlow {
        val hosts = (subnets.flatMap { s -> (1..254).map { "$s.$it" } } + extraHosts).distinct()
        val gate = Semaphore(48)
        val selector = TcpConnector()
        val seen = mutableSetOf<String>()
        val seenLock = Mutex()
        suspend fun offer(d: DiscoveredDevice) {
            val ip = parseAddress(d.address)?.second?.let { parseTarget(it).host } ?: d.address
            if (seenLock.withLock { seen.add(ip) }) send(d)
        }
        try {
            coroutineScope {
                // ONVIF cameras answer a multicast probe directly, so they usually show up first.
                if (onvifDiscovery) launch {
                    discoverOnvifCameras().forEach { m ->
                        val ip = m.host ?: return@forEach
                        val target = targetOf(ip, m.port, m.path)
                        val label = listOfNotNull(m.name, m.hardware).distinct().joinToString(" ").ifBlank { "ONVIF camera" }
                        offer(DiscoveredDevice(
                            id = address(IntegrationKind.CAMERA, target), name = "Camera · $label", type = DeviceType.CAMERA,
                            protocol = Protocol.WIFI, address = address(IntegrationKind.CAMERA, target), signalDbm = -50,
                        ))
                    }
                }
                hosts.forEach { ip ->
                    launch { gate.withPermit { probe(ip, selector)?.let { offer(it) } } }
                }
            }
        } finally {
            selector.close()
        }
    }

    private suspend fun probe(ip: String, selector: TcpConnector): DiscoveredDevice? {
        if (tcpOpen(ip, 1883, selector)) return DiscoveredDevice(
            id = address(IntegrationKind.MQTT, ip), name = "MQTT broker", type = DeviceType.SENSOR,
            protocol = Protocol.MQTT, address = address(IntegrationKind.MQTT, ip), signalDbm = -40,
        )
        if (!tcpOpen(ip, 80, selector)) return rtspCamera(ip, selector)
        get("http://$ip/shelly")?.let { body ->
            val j = parseJsonOrNull(body)
            if (j != null && (j.str("type") != null || j.int("gen") != null)) {
                val name = j.str("name") ?: j.str("id") ?: j.str("app") ?: j.str("type") ?: "Shelly"
                return found(IntegrationKind.SHELLY, ip, "Shelly · $name", if (j.str("app")?.contains("Dimmer") == true) DeviceType.LIGHT else DeviceType.SWITCH)
            }
        }
        get("http://$ip/cm?cmnd=Status")?.let { body ->
            val st = parseJsonOrNull(body).obj("Status")
            if (st != null) {
                val name = st.arr("FriendlyName")?.firstOrNull()?.toString()?.trim('"') ?: st.str("DeviceName") ?: "Tasmota"
                return found(IntegrationKind.TASMOTA, ip, "Tasmota · $name", DeviceType.SWITCH)
            }
        }
        get("http://$ip/")?.let { body ->
            if (body.contains("esphome", ignoreCase = true) || body.contains("esp-app")) {
                val title = Regex("<title>(.*?)</title>").find(body)?.groupValues?.get(1) ?: "node"
                return found(IntegrationKind.ESPHOME, ip, "ESPHome · $title", DeviceType.LIGHT)
            }
        }
        return rtspCamera(ip, selector)
    }

    /** Anything with the RTSP port open is almost certainly a camera / NVR. */
    private suspend fun rtspCamera(ip: String, selector: TcpConnector): DiscoveredDevice? =
        if (tcpOpen(ip, 554, selector)) found(IntegrationKind.CAMERA, ip, "Camera · RTSP $ip", DeviceType.CAMERA) else null

    private fun found(kind: IntegrationKind, ip: String, name: String, type: DeviceType) = DiscoveredDevice(
        id = address(kind, ip), name = name, type = type, protocol = Protocol.WIFI, address = address(kind, ip), signalDbm = -50,
    )

    private suspend fun tcpOpen(ip: String, port: Int, selector: TcpConnector): Boolean =
        withTimeoutOrNull(700) {
            runCatchingCancellable { selector.connect(ip, port).close(); true }.getOrDefault(false)
        } ?: false

    private suspend fun get(url: String): String? = runCatchingCancellable {
        val r = http.get(url) { timeout { requestTimeoutMillis = 2_000; connectTimeoutMillis = 800 } }
        if (r.status.isSuccess()) r.bodyAsText().take(64_000) else null
    }.getOrNull()

    companion object {
        fun address(kind: IntegrationKind, ip: String) = "${kind.name.lowercase()}://$ip"
        fun parseAddress(a: String): Pair<IntegrationKind, String>? {
            val kind = IntegrationKind.entries.firstOrNull { a.startsWith(it.name.lowercase() + "://") } ?: return null
            return kind to a.substringAfter("://")
        }

        /** Where a discovered device lives: [path] is only set for non-default ONVIF device-service paths. */
        data class Target(val host: String, val port: Int?, val path: String?)

        /** `ip[:port][/path]`; the path is dropped when it is the default so addresses stay short. */
        fun targetOf(ip: String, port: Int?, path: String?): String =
            (if (port == null || port == 80) ip else "$ip:$port") + (path?.takeIf { it != DEFAULT_ONVIF_PATH } ?: "")

        fun parseTarget(target: String): Target {
            val hostPort = target.substringBefore('/')
            val path = target.substringAfter('/', "").takeIf { it.isNotEmpty() }?.let { "/$it" }
            return Target(hostPort.substringBefore(':'), hostPort.substringAfter(':', "").toIntOrNull(), path)
        }

        fun subnetOf(ip: String): String? = ip.split('.').takeIf { it.size == 4 && it.all { p -> p.toIntOrNull() != null } }?.take(3)?.joinToString(".")
    }
}

