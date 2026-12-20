package com.homecore.smarthome.integration.net

import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.HttpTimeoutConfig
import io.ktor.client.plugins.timeout
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.header
import io.ktor.client.request.prepareRequest
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpMethod
import io.ktor.http.Url
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readUTF8Line
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeout
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** A fully read HTTP response (body capped at the request's `maxBytes`). */
class HttpReply(val status: Int, val headers: Map<String, List<String>>, val body: String) {
    val ok: Boolean get() = status in 200..299
    fun header(name: String): String? = headers[name.lowercase()]?.firstOrNull()
    fun headers(name: String): List<String> = headers[name.lowercase()].orEmpty()
}

class NetHttpException(message: String, val status: Int? = null) : Exception(message)

/**
 * The small HTTP surface the native integrations use (Hue CLIP, Sonos SOAP, Open-Meteo, CalDAV, iCal). Tests plug in a fake;
 * production uses [KtorNetHttp]. Every call has a timeout and a response size cap.
 */
interface NetHttp {
    suspend fun request(
        method: String,
        url: String,
        headers: Map<String, String> = emptyMap(),
        body: String? = null,
        timeoutMs: Long = 10_000,
        maxBytes: Int = DEFAULT_MAX_BODY,
    ): HttpReply

    /**
     * Reads a long-lived text response line by line (Server-Sent Events) until it ends, fails or the caller is cancelled.
     * [onOpen] runs once the response headers arrived with a 2xx status.
     */
    suspend fun streamLines(
        url: String,
        headers: Map<String, String> = emptyMap(),
        connectTimeoutMs: Long = 10_000,
        onOpen: () -> Unit = {},
        onLine: suspend (String) -> Unit,
    )

    fun close() {}

    companion object {
        const val DEFAULT_MAX_BODY = 1_048_576
    }
}

/**
 * [NetHttp] on a Ktor [HttpClient]. The client never follows redirects itself: they are followed by hand (at most 3), only to
 * the same origin (scheme + host + port), never to a weaker scheme, and with every credential header dropped on each hop.
 * Each call carries its own timeouts so the integration's budget is not cut by the shared client's defaults.
 */
class KtorNetHttp(client: HttpClient, private val ownsClient: Boolean = false) : NetHttp {
    private val client: HttpClient = client.config {
        followRedirects = false
        install(HttpTimeout)
    }

    override suspend fun request(method: String, url: String, headers: Map<String, String>, body: String?, timeoutMs: Long, maxBytes: Int): HttpReply {
        var target = url
        var hops = 0
        var m = method
        var payload = body
        var hdrs = headers
        while (true) {
            val reply = once(m, target, hdrs, payload, timeoutMs, maxBytes)
            val location = reply.header("location")
            if (reply.status in REDIRECTS && location != null) {
                if (hops >= MAX_REDIRECTS) throw NetHttpException("Too many redirects")
                val next = RedirectPolicy.next(target, location)
                hdrs = RedirectPolicy.stripCredentials(hdrs)
                if (reply.status == 303 || ((reply.status == 301 || reply.status == 302) && m.equals("POST", true))) { m = "GET"; payload = null; hdrs = hdrs.filterKeys { !it.equals("content-type", true) } }
                target = next; hops++
                continue
            }
            return reply
        }
    }

    private suspend fun once(method: String, url: String, headers: Map<String, String>, body: String?, timeoutMs: Long, maxBytes: Int): HttpReply = try {
        withTimeout(timeoutMs) {
            client.prepareRequest(url) {
                this.method = HttpMethod.parse(method)
                configure(headers)
                if (body != null) setBody(body)
                timeout {
                    requestTimeoutMillis = timeoutMs
                    connectTimeoutMillis = timeoutMs
                    socketTimeoutMillis = timeoutMs
                }
            }.execute { r ->
                val bytes = readCapped(r.bodyAsChannel(), maxBytes)
                HttpReply(r.status.value, r.headers.entries().associate { it.key.lowercase() to it.value }, bytes.decodeToString())
            }
        }
    } catch (e: CancellationException) {
        if (e is kotlinx.coroutines.TimeoutCancellationException) throw NetHttpException("Timed out after ${timeoutMs}ms") else throw e
    } catch (e: io.ktor.client.plugins.HttpRequestTimeoutException) {
        throw NetHttpException("Timed out after ${timeoutMs}ms")
    }

    private fun HttpRequestBuilder.configure(headers: Map<String, String>) { headers.forEach { (k, v) -> header(k, v) } }

    override suspend fun streamLines(url: String, headers: Map<String, String>, connectTimeoutMs: Long, onOpen: () -> Unit, onLine: suspend (String) -> Unit) {
        // Connect (headers) under a timeout; the body then streams for as long as the server keeps it open.
        client.prepareRequest(url) {
            method = HttpMethod.Get
            configure(headers)
            timeout {
                requestTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS
                connectTimeoutMillis = connectTimeoutMs
                socketTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS
            }
        }.execute { r: HttpResponse ->
            if (r.status.value !in 200..299) throw NetHttpException("HTTP ${r.status.value}", r.status.value)
            onOpen()
            val ch = r.bodyAsChannel()
            while (true) {
                val line = ch.readUTF8Line(MAX_LINE) ?: break
                onLine(line)
            }
        }
    }

    override fun close() { if (ownsClient) client.close() }

    private companion object {
        val REDIRECTS = setOf(301, 302, 303, 307, 308)
        const val MAX_REDIRECTS = 3
        const val MAX_LINE = 65_536
    }
}

/** Redirect rules shared by [KtorNetHttp] (kept separate so they can be tested without a network). */
internal object RedirectPolicy {
    private fun origin(u: Url) = Triple(u.protocol.name.lowercase(), u.host.lowercase(), u.port)

    /** Resolves [location] against [base]; refuses another origin and any downgrade from https. */
    fun next(base: String, location: String): String {
        val b = runCatching { Url(base) }.getOrNull() ?: throw NetHttpException("Bad URL")
        val resolved = if (location.startsWith("http://") || location.startsWith("https://")) location
        else "${b.protocol.name}://${b.host}:${b.port}" + (if (location.startsWith("/")) location else "/$location")
        val n = runCatching { Url(resolved) }.getOrNull() ?: throw NetHttpException("Bad redirect")
        if (b.protocol.name.equals("https", true) && !n.protocol.name.equals("https", true)) throw NetHttpException("Redirect to a weaker scheme refused")
        if (origin(b) != origin(n)) throw NetHttpException("Redirect to another origin refused")
        return resolved
    }

    private val SENSITIVE = listOf("authorization", "auth", "key", "token", "cookie", "secret", "password")

    /** Drops Authorization and every custom authentication header (hue-application-key, x-api-key, ...). */
    fun stripCredentials(headers: Map<String, String>): Map<String, String> =
        headers.filterKeys { k -> val l = k.lowercase(); SENSITIVE.none { it in l } }
}

/** Reads at most [max] bytes of [ch]; a longer body is an error (never a silent truncation). */
internal suspend fun readCapped(ch: ByteReadChannel, max: Int): ByteArray {
    val out = ArrayList<ByteArray>()
    var total = 0
    val buf = ByteArray(8192)
    while (true) {
        val n = ch.readAvailable(buf, 0, buf.size)
        if (n < 0) break
        if (n == 0) { if (ch.isClosedForRead) break else continue }
        total += n
        if (total > max) throw NetHttpException("Response larger than $max bytes")
        out += buf.copyOf(n)
    }
    val all = ByteArray(total)
    var o = 0
    for (c in out) { c.copyInto(all, o); o += c.size }
    return all
}

/** The hub's shared client wrapped as [NetHttp]. */
fun HttpClient.asNetHttp(): NetHttp = KtorNetHttp(this)

/** A client that trusts exactly the certificate [policy] allows (Hue bridges present self-signed / private-CA certificates). */
fun pinnedNetHttp(policy: TlsPinPolicy): NetHttp = KtorNetHttp(createPinnedHttpClient(policy), ownsClient = true)

/**
 * Certificate pinning with trust on first use: a certificate is accepted when its SHA-256 fingerprint equals [expected]. With no
 * [expected] and [trustOnFirstUse] the first fingerprint seen is locked atomically (even when handshakes race) and every later
 * handshake must present that same certificate. [observed] is the pinned fingerprint (store it, then pass it as [expected]).
 */
@OptIn(ExperimentalAtomicApi::class)
class TlsPinPolicy(val expected: String?, val trustOnFirstUse: Boolean = false) {
    private val locked = AtomicReference<String?>(expected?.let { normalizeFingerprint(it) })

    /** The fingerprint this policy is pinned to (the expected one, or the first one seen), or null while nothing is pinned. */
    val observed: String? get() = locked.load()?.chunked(2)?.joinToString(":")

    fun accepts(leafDer: ByteArray): Boolean {
        val fp = normalizeFingerprint(fingerprintSha256(leafDer))
        while (true) {
            val cur = locked.load()
            if (cur != null) return cur == fp
            if (!trustOnFirstUse) return false
            if (locked.compareAndSet(null, fp)) return true
        }
    }
}

/** A Ktor client whose TLS layer only trusts what [policy] accepts. Not available in browsers. */
expect fun createPinnedHttpClient(policy: TlsPinPolicy): HttpClient

/** Opens a TLS connection to [host]:[port] without verifying the certificate (Cast devices use device-issued certs). */
expect suspend fun openUnverifiedTls(host: String, port: Int, timeoutMs: Long): TcpConnection

/** One UDP datagram received from [host]. */
class UdpReply(val host: String, val data: ByteArray)

/**
 * Sends [payload] to [host]:[port] (twice, UDP is lossy) from an ephemeral port and collects the datagrams sent back
 * within [windowMs], at most [maxReplies] of at most [maxSize] bytes. Empty on platforms without UDP (browsers).
 */
expect suspend fun udpExchange(payload: ByteArray, host: String, port: Int, windowMs: Long, maxReplies: Int = 64, maxSize: Int = 4096): List<UdpReply>

/**
 * Whether plain-http (simulator) endpoints may be used: `HOMECORE_ALLOW_INSECURE_TEST=1` in the environment (server, desktop
 * tests) or a debug build. Always false on iOS and in browsers.
 */
expect fun insecureTestAllowed(): Boolean
