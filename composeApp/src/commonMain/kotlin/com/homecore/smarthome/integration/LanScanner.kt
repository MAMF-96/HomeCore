package com.homecore.smarthome.integration

import com.homecore.smarthome.integration.mqtt.parseJsonOrNull
import com.homecore.smarthome.model.DeviceType
import com.homecore.smarthome.model.DiscoveredDevice
import com.homecore.smarthome.model.IntegrationKind
import com.homecore.smarthome.model.Protocol
import io.ktor.client.HttpClient
import io.ktor.client.plugins.timeout
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.aSocket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Finds Shelly, Tasmota and ESPHome devices and MQTT brokers on the local /24 by probing their
 * well-known HTTP endpoints (no mDNS permission needed). Every hit is offered for one-tap pairing.
 */
class LanScanner(private val http: HttpClient) {

    fun scan(subnets: Collection<String>, extraHosts: Collection<String> = emptyList()): Flow<DiscoveredDevice> = channelFlow {
        val hosts = (subnets.flatMap { s -> (1..254).map { "$s.$it" } } + extraHosts).distinct()
        val gate = Semaphore(48)
        val selector = SelectorManager(Dispatchers.IO)
        try {
            coroutineScope {
                hosts.forEach { ip ->
                    launch { gate.withPermit { probe(ip, selector)?.let { send(it) } } }
                }
            }
        } finally {
            selector.close()
        }
    }

    private suspend fun probe(ip: String, selector: SelectorManager): DiscoveredDevice? {
        if (tcpOpen(ip, 1883, selector)) return DiscoveredDevice(
            id = address(IntegrationKind.MQTT, ip), name = "MQTT broker", type = DeviceType.SENSOR,
            protocol = Protocol.MQTT, address = address(IntegrationKind.MQTT, ip), signalDbm = -40,
        )
        if (!tcpOpen(ip, 80, selector)) return null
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
        return null
    }

    private fun found(kind: IntegrationKind, ip: String, name: String, type: DeviceType) = DiscoveredDevice(
        id = address(kind, ip), name = name, type = type, protocol = Protocol.WIFI, address = address(kind, ip), signalDbm = -50,
    )

    private suspend fun tcpOpen(ip: String, port: Int, selector: SelectorManager): Boolean =
        withTimeoutOrNull(700) {
            runCatching { aSocket(selector).tcp().connect(ip, port).close(); true }.getOrDefault(false)
        } ?: false

    private suspend fun get(url: String): String? = runCatching {
        val r = http.get(url) { timeout { requestTimeoutMillis = 2_000; connectTimeoutMillis = 800 } }
        if (r.status.isSuccess()) r.bodyAsText().take(64_000) else null
    }.getOrNull()

    companion object {
        fun address(kind: IntegrationKind, ip: String) = "${kind.name.lowercase()}://$ip"
        fun parseAddress(a: String): Pair<IntegrationKind, String>? {
            val kind = IntegrationKind.entries.firstOrNull { a.startsWith(it.name.lowercase() + "://") } ?: return null
            return kind to a.substringAfter("://")
        }
        fun subnetOf(ip: String): String? = ip.split('.').takeIf { it.size == 4 && it.all { p -> p.toIntOrNull() != null } }?.take(3)?.joinToString(".")
    }
}

