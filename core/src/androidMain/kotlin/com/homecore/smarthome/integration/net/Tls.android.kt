package com.homecore.smarthome.integration.net

import io.ktor.client.HttpClient
import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.Socket
import io.ktor.network.sockets.aSocket
import io.ktor.network.sockets.openReadChannel
import io.ktor.network.sockets.openWriteChannel
import io.ktor.network.tls.tls
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.ByteWriteChannel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withTimeout
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

/** Accepts exactly the certificate the [policy] allows (SHA-256 pin, or trust on first use). The host name is not checked: the pin is the identity. */
private class PinTrustManager(private val policy: TlsPinPolicy) : X509TrustManager {
    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = throw CertificateException("Client certificates are not accepted")
    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        val leaf = chain?.firstOrNull() ?: throw CertificateException("No certificate")
        if (!policy.accepts(leaf.encoded)) throw CertificateException("The certificate does not match the pinned fingerprint")
    }
    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}

private object TrustAll : X509TrustManager {
    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}

actual fun createPinnedHttpClient(policy: TlsPinPolicy): HttpClient = HttpClient(io.ktor.client.engine.okhttp.OkHttp) {
    engine {
        config {
            val tm = PinTrustManager(policy)
            val ctx = SSLContext.getInstance("TLS").apply { init(null, arrayOf(tm), null) }
            sslSocketFactory(ctx.socketFactory, tm)
            hostnameVerifier { _, _ -> true }
        }
    }
}

private class TlsConnection(private val socket: Socket, private val selector: SelectorManager) : TcpConnection {
    override val input: ByteReadChannel = socket.openReadChannel()
    override val output: ByteWriteChannel = socket.openWriteChannel(autoFlush = false)
    override fun close() { runCatching { socket.close() }; runCatching { selector.close() } }
}

actual suspend fun openUnverifiedTls(host: String, port: Int, timeoutMs: Long): TcpConnection {
    val selector = SelectorManager(Dispatchers.IO)
    try {
        return withTimeout(timeoutMs) {
            val raw = aSocket(selector).tcp().connect(host, port)
            val tls = raw.tls(Dispatchers.IO) { trustManager = TrustAll }
            TlsConnection(tls, selector)
        }
    } catch (e: Throwable) {
        selector.close(); throw e
    }
}

actual fun insecureTestAllowed(): Boolean = System.getenv("HOMECORE_ALLOW_INSECURE_TEST") == "1"
