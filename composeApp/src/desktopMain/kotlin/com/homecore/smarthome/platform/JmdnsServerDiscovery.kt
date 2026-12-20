package com.homecore.smarthome.platform

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.Inet4Address
import java.net.NetworkInterface
import javax.jmdns.JmDNS

/** Desktop: browses `_homecore._tcp` with JmDNS on the first LAN IPv4 interface. Failures give an empty list. */
object JmdnsServerDiscovery : ServerDiscovery {
    private const val TYPE = "_homecore._tcp.local."

    override suspend fun discover(timeoutMs: Long): List<DiscoveredServer> = withContext(Dispatchers.IO) {
        runCatching {
            val address = NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback && !it.isVirtual }
                .flatMap { it.inetAddresses.toList() }
                .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }
            val dns = if (address != null) JmDNS.create(address) else JmDNS.create()
            try {
                dns.list(TYPE, timeoutMs.coerceIn(500, 10_000)).mapNotNull { info ->
                    val host = info.inet4Addresses.firstOrNull()?.hostAddress ?: info.hostAddresses.firstOrNull() ?: return@mapNotNull null
                    DiscoveredServer(info.name, host, info.port, info.getPropertyString("version"))
                }.distinctBy { it.host to it.port }
            } finally {
                dns.close()
            }
        }.getOrDefault(emptyList())
    }
}
