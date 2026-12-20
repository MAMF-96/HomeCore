package com.homecore.smarthome.integration.net

import io.ktor.client.HttpClient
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

/** [NetHttp] on a Ktor [HttpClient]. Redirects are followed by hand, only to the same host, at most 3 times. */
class KtorNetHttp(private val client: HttpClient, private val ownsClient: Boolean = false) : NetHttp {

    override suspend fun request(method: String, url: String, headers: Map<String, String>, body: String?, timeoutMs: Long, maxBytes: Int): HttpReply {
        var target = url
        var hops = 0
        while (true) {
            val reply = once(method, target, headers, body, timeoutMs, maxBytes)
            val location = reply.header("location")
            if (reply.status in REDIRECTS && location != null && hops < 3) {
                val next = resolve(target, location)
                if (hostOf(next) != hostOf(url)) throw NetHttpException("Redirect to another host refused")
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
            }.execute { r ->
                val bytes = readCapped(r.bodyAsChannel(), maxBytes)
                HttpReply(r.status.value, r.headers.entries().associate { it.key.lowercase() to it.value }, bytes.decodeToString())
            }
        }
    } catch (e: CancellationException) {
        if (e is kotlinx.coroutines.TimeoutCancellationException) throw NetHttpException("Timed out after ${timeoutMs}ms") else throw e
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
        const val MAX_LINE = 65_536

        fun hostOf(url: String) = runCatching { Url(url).host.lowercase() }.getOrNull()

        fun resolve(base: String, location: String): String =
            if (location.startsWith("http://") || location.startsWith("https://")) location
            else runCatching { val b = Url(base); "${b.protocol.name}://${b.host}:${b.port}" + (if (location.startsWith("/")) location else "/$location") }.getOrDefault(location)
    }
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
 * Certificate pinning with trust on first use: a certificate is accepted when its SHA-256 fingerprint equals [expected]; with no
 * [expected] and [trustOnFirstUse] the first one seen is accepted and recorded in [observed] (store it, then pass it as [expected]).
 */
class TlsPinPolicy(val expected: String?, val trustOnFirstUse: Boolean = false) {
    var observed: String? = null
        private set

    fun accepts(leafDer: ByteArray): Boolean {
        val fp = fingerprintSha256(leafDer)
        observed = fp
        return if (expected != null) normalizeFingerprint(expected) == normalizeFingerprint(fp) else trustOnFirstUse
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
