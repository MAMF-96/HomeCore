package com.homecore.server.discovery

import java.net.Inet4Address
import java.net.NetworkInterface

/** The address other devices on the LAN can reach this machine at, for pairing payloads. */
object LanAddress {
    /** A private (RFC 1918) IPv4 address when there is one, else any non-loopback IPv4; null when there is none. */
    fun primaryIpv4(): String? {
        val addresses = runCatching { NetworkInterface.getNetworkInterfaces()?.toList().orEmpty() }.getOrDefault(emptyList())
            .filter { runCatching { it.isUp && !it.isLoopback }.getOrDefault(false) }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .filter { !it.isLoopbackAddress && !it.isLinkLocalAddress }
        return (addresses.firstOrNull { it.isSiteLocalAddress } ?: addresses.firstOrNull())?.hostAddress
    }
}
