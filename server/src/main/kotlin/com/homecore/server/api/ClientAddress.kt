package com.homecore.server.api

import io.ktor.server.application.ApplicationCall
import io.ktor.server.plugins.origin
import java.net.InetAddress

/** The address a request really comes from, used for rate limits. */
object ClientAddress {
    /**
     * [peer] is the TCP peer. `X-Forwarded-For` is honoured only when the peer is a loopback address or one of
     * [trustedProxies] (`HOMECORE_TRUSTED_PROXIES`); the chain is then read from the right, skipping trusted hops, and
     * the first untrusted address is the client. Anything malformed falls back to the peer.
     */
    fun resolve(peer: String, forwardedFor: String?, trustedProxies: Set<String>): String {
        val trusted = trustedProxies.mapTo(HashSet()) { canonicalEntry(it) }
        val me = canonical(peer)
        if (forwardedFor.isNullOrBlank() || !(isLoopback(me) || isTrusted(me, trusted))) return me
        val chain = forwardedFor.split(',').map { canonical(it.trim()) }
        if (chain.isEmpty() || chain.any { !isIpLiteral(it) }) return me
        for (hop in chain.asReversed()) {
            if (!isTrusted(hop, trusted)) return hop
        }
        return chain.first()
    }

    /**
     * Whether the request counts as LAN-local (for `local_only` webhooks). A direct peer is judged by its own address.
     * A request from a loopback address or a trusted proxy is local only when its `X-Forwarded-For` header is present,
     * well formed, and names a LAN client: a missing or malformed header from a proxy is never local. The forwarded
     * address is not trusted for anything else (rate limits use [resolve]).
     */
    fun isLocal(peer: String, forwardedFor: String?, trustedProxies: Set<String>): Boolean {
        val trusted = trustedProxies.mapTo(HashSet()) { canonicalEntry(it) }
        val me = canonical(peer)
        if (!(isLoopback(me) || isTrusted(me, trusted))) return isLanAddress(me)
        if (forwardedFor == null) return false
        val chain = forwardedFor.split(',').map { canonical(it.trim()) }
        if (chain.any { !isIpLiteral(it) }) return false
        return isLanAddress(resolve(peer, forwardedFor, trustedProxies))
    }

    /** Trusted-proxy entries must be IP literals or CIDR ranges (`172.20.0.0/16`); anything else is a configuration error. */
    fun validateTrustedProxies(values: Collection<String>): Set<String> {
        val bad = values.filter { !isIpLiteral(it) && parseCidr(it) == null }
        require(bad.isEmpty()) { "HOMECORE_TRUSTED_PROXIES must be IP addresses or CIDR ranges, got: ${bad.joinToString()}" }
        return values.mapTo(LinkedHashSet()) { canonicalEntry(it) }
    }

    /** An address (canonical) or a `ip/prefix` range; the range is returned with its address canonicalised. */
    private fun canonicalEntry(value: String): String = parseCidr(value)?.let { (addr, prefix) -> canonical(addr) + "/" + prefix } ?: canonical(value)

    private fun isTrusted(address: String, entries: Set<String>): Boolean {
        if (address in entries) return true
        if (!isIpLiteral(address)) return false
        return entries.any { e -> '/' in e && parseCidr(e)?.let { (net, prefix) -> cidrContains(net, prefix, address) } == true }
    }

    private fun parseCidr(value: String): Pair<String, Int>? {
        val slash = value.indexOf('/')
        if (slash <= 0) return null
        val addr = value.substring(0, slash)
        val prefix = value.substring(slash + 1).toIntOrNull() ?: return null
        if (!isIpLiteral(addr)) return null
        val bits = InetAddress.getByName(addr).address.size * 8
        return if (prefix in 0..bits) addr to prefix else null
    }

    private fun cidrContains(network: String, prefix: Int, address: String): Boolean {
        val n = InetAddress.getByName(network).address
        val a = InetAddress.getByName(address).address
        if (n.size != a.size) return false
        var left = prefix
        for (i in n.indices) {
            if (left <= 0) break
            val mask = if (left >= 8) 0xFF else (0xFF shl (8 - left)) and 0xFF
            if ((n[i].toInt() and mask) != (a[i].toInt() and mask)) return false
            left -= 8
        }
        return true
    }

    private fun isLoopback(address: String): Boolean =
        address.equals("localhost", ignoreCase = true) || (isIpLiteral(address) && InetAddress.getByName(address).isLoopbackAddress)

    /** True for IPv4/IPv6 literals only: no DNS lookup can happen. */
    fun isIpLiteral(value: String): Boolean {
        // Only IPv6 (has a colon) or dotted IPv4 shapes reach getByName, so it never resolves a host name.
        val shaped = IP_LITERAL.matches(value) && (':' in value || value.count { it == '.' } == 3)
        return shaped && runCatching { InetAddress.getByName(value).address.size }.map { it == 4 || it == 16 }.getOrDefault(false)
    }

    private fun canonical(value: String): String =
        if (isIpLiteral(value)) runCatching { InetAddress.getByName(value).hostAddress }.getOrDefault(value) else value

    private val IP_LITERAL = Regex("^[0-9A-Fa-f:.]+$")
}

/** The rate-limit key for the request: see [ClientAddress.resolve]. */
fun ApplicationCall.clientAddress(trustedProxies: Set<String>): String =
    ClientAddress.resolve(request.origin.remoteHost, request.headers["X-Forwarded-For"], trustedProxies)
