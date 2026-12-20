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
        val trusted = trustedProxies.mapTo(HashSet()) { canonical(it) }
        val me = canonical(peer)
        if (forwardedFor.isNullOrBlank() || !(isLoopback(me) || me in trusted)) return me
        val chain = forwardedFor.split(',').map { canonical(it.trim()) }
        if (chain.isEmpty() || chain.any { !isIpLiteral(it) }) return me
        for (hop in chain.asReversed()) {
            if (hop !in trusted) return hop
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
        val trusted = trustedProxies.mapTo(HashSet()) { canonical(it) }
        val me = canonical(peer)
        if (!(isLoopback(me) || me in trusted)) return isLanAddress(me)
        if (forwardedFor == null) return false
        val chain = forwardedFor.split(',').map { canonical(it.trim()) }
        if (chain.any { !isIpLiteral(it) }) return false
        return isLanAddress(resolve(peer, forwardedFor, trustedProxies))
    }

    /** Trusted-proxy entries must be IP literals; anything else is a configuration error. */
    fun validateTrustedProxies(values: Collection<String>): Set<String> {
        val bad = values.filter { !isIpLiteral(it) }
        require(bad.isEmpty()) { "HOMECORE_TRUSTED_PROXIES must be IP addresses, got: ${bad.joinToString()}" }
        return values.mapTo(LinkedHashSet()) { canonical(it) }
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
