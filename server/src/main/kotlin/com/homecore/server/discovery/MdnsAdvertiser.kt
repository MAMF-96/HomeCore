package com.homecore.server.discovery

import org.slf4j.LoggerFactory
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import javax.jmdns.JmDNS
import javax.jmdns.ServiceInfo

/**
 * Advertises the server on the LAN as `_homecore._tcp` (JmDNS) so the app can find it. TXT records: `version`,
 * `path` (WebSocket path), `name` (location name). Failures are logged and ignored: mDNS is a convenience, the
 * server works without it. Disable with `HOMECORE_MDNS=0`.
 */
class MdnsAdvertiser(
    private val instanceName: String,
    private val port: Int,
    private val version: String,
) : AutoCloseable {
    private val log = LoggerFactory.getLogger("homecore.server.mdns")

    @Volatile
    private var jmdns: JmDNS? = null

    /** Starts advertising on a background thread (JmDNS start-up can take a few seconds). */
    fun startAsync() {
        Thread({
            try {
                val address = lanAddress()
                val dns = if (address != null) JmDNS.create(address, "homecore") else JmDNS.create()
                val info = ServiceInfo.create(
                    SERVICE_TYPE, instanceName.take(63).ifBlank { "HomeCore" }, port, 0, 0,
                    mapOf("version" to version, "path" to "/api/websocket", "name" to instanceName.take(63)),
                )
                dns.registerService(info)
                jmdns = dns
                log.info("mDNS: advertising {} '{}' on {}:{}", SERVICE_TYPE, info.name, address?.hostAddress ?: "default interface", port)
            } catch (e: Exception) {
                log.warn("mDNS advertising failed (the server keeps running; the app can still connect by address): {}", e.toString())
            }
        }, "homecore-mdns").apply { isDaemon = true }.start()
    }

    override fun close() {
        val dns = jmdns ?: return
        jmdns = null
        runCatching {
            dns.unregisterAllServices()
            dns.close()
        }
    }

    /** First up, non-loopback, non-virtual site-local IPv4 address; null lets JmDNS choose. */
    private fun lanAddress(): InetAddress? = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback && !it.isVirtual && !it.isPointToPoint }
            .flatMap { it.inetAddresses.toList() }
            .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }
    }.getOrNull()

    companion object {
        const val SERVICE_TYPE = "_homecore._tcp.local."
    }
}
