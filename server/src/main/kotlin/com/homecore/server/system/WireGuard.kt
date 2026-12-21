package com.homecore.server.system

import java.security.KeyPairGenerator
import java.security.spec.NamedParameterSpec
import java.util.Base64

/**
 * Helper for people who run WireGuard next to HomeCore: generates a key pair for a phone and writes the phone's
 * `[Interface]/[Peer]` config plus the `[Peer]` block to paste on the WireGuard server. Nothing is stored or logged; the
 * private key exists only in the reply to the admin who asked. HomeCore does not run or configure WireGuard itself.
 */
object WireGuard {
    class Peer(val privateKey: String, val publicKey: String)

    data class Result(val clientConfig: String, val serverPeer: String, val publicKey: String)

    private val ENDPOINT = Regex("[A-Za-z0-9.\\-\\[\\]:]{1,253}:\\d{1,5}")
    private val KEY = Regex("[A-Za-z0-9+/]{43}=")
    private val CIDR = Regex("[0-9a-fA-F:.]{2,45}/\\d{1,3}")

    /** X25519 key pair in WireGuard's base64 form (32 raw bytes each). */
    fun generateKeyPair(): Peer {
        val kp = KeyPairGenerator.getInstance("X25519").apply { initialize(NamedParameterSpec.X25519) }.generateKeyPair()
        // PKCS#8 / X.509 encodings end in the 32 raw key bytes.
        val priv = kp.private.encoded.takeLast(32).toByteArray()
        val pub = kp.public.encoded.takeLast(32).toByteArray()
        val b64 = Base64.getEncoder()
        return Peer(b64.encodeToString(priv), b64.encodeToString(pub))
    }

    /**
     * [serverPublicKey] and [endpoint] (`host:port`) describe the WireGuard server; [clientAddress] is the phone's tunnel
     * address (`10.8.0.2/32`); [allowedIps] defaults to the tunnel subnet only (split tunnel, not all traffic).
     */
    fun generate(serverPublicKey: String, endpoint: String, clientAddress: String, allowedIps: String = "10.8.0.0/24", dns: String? = null, presharedKey: Boolean = true): Result {
        require(KEY.matches(serverPublicKey)) { "Invalid server public key" }
        require(ENDPOINT.matches(endpoint)) { "endpoint must be host:port" }
        require(CIDR.matches(clientAddress)) { "Invalid client address" }
        require(allowedIps.split(',').all { CIDR.matches(it.trim()) }) { "Invalid allowed IPs" }
        require(dns == null || Regex("[0-9a-fA-F:.]{2,45}").matches(dns)) { "Invalid DNS address" }
        val peer = generateKeyPair()
        val psk = if (presharedKey) ByteArray(32).also(java.security.SecureRandom()::nextBytes).let { Base64.getEncoder().encodeToString(it) } else null
        val client = buildString {
            appendLine("[Interface]")
            appendLine("PrivateKey = ${peer.privateKey}")
            appendLine("Address = $clientAddress")
            if (dns != null) appendLine("DNS = $dns")
            appendLine()
            appendLine("[Peer]")
            appendLine("PublicKey = $serverPublicKey")
            if (psk != null) appendLine("PresharedKey = $psk")
            appendLine("Endpoint = $endpoint")
            appendLine("AllowedIPs = $allowedIps")
            appendLine("PersistentKeepalive = 25")
        }
        val server = buildString {
            appendLine("[Peer]")
            appendLine("PublicKey = ${peer.publicKey}")
            if (psk != null) appendLine("PresharedKey = $psk")
            appendLine("AllowedIPs = $clientAddress")
        }
        return Result(client, server, peer.publicKey)
    }
}
