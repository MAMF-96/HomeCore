package com.homecore.smarthome.integration.net

import io.ktor.client.HttpClient
import io.ktor.client.engine.darwin.Darwin
import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.Socket
import io.ktor.network.sockets.aSocket
import io.ktor.network.sockets.openReadChannel
import io.ktor.network.sockets.openWriteChannel
import io.ktor.network.tls.tls
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.ByteWriteChannel
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.get
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withTimeout
import platform.Foundation.NSURLAuthenticationMethodServerTrust
import platform.Foundation.NSURLCredential
import platform.Foundation.NSURLSessionAuthChallengeCancelAuthenticationChallenge
import platform.Foundation.NSURLSessionAuthChallengePerformDefaultHandling
import platform.Foundation.NSURLSessionAuthChallengeUseCredential
import platform.Foundation.credentialForTrust
import platform.Foundation.serverTrust
import platform.Security.SecCertificateCopyData
import platform.Security.SecTrustGetCertificateAtIndex
import platform.CoreFoundation.CFDataGetBytePtr
import platform.CoreFoundation.CFDataGetLength
import platform.CoreFoundation.CFRelease

/** Pins the leaf certificate through NSURLSession's server-trust challenge. */
@OptIn(ExperimentalForeignApi::class)
actual fun createPinnedHttpClient(policy: TlsPinPolicy): HttpClient = HttpClient(Darwin) {
    engine {
        handleChallenge { _, _, challenge, completionHandler ->
            val space = challenge.protectionSpace
            val trust = space.serverTrust
            if (space.authenticationMethod != NSURLAuthenticationMethodServerTrust || trust == null) {
                completionHandler(NSURLSessionAuthChallengePerformDefaultHandling, null)
            } else {
                val cert = SecTrustGetCertificateAtIndex(trust, 0)
                val data = cert?.let { SecCertificateCopyData(it) }
                val der = data?.let { d ->
                    val n = CFDataGetLength(d).toInt()
                    val ptr = CFDataGetBytePtr(d)
                    ByteArray(n) { i -> ptr!![i].toByte() }.also { CFRelease(d) }
                }
                if (der != null && policy.accepts(der)) {
                    completionHandler(NSURLSessionAuthChallengeUseCredential, NSURLCredential.credentialForTrust(trust))
                } else {
                    completionHandler(NSURLSessionAuthChallengeCancelAuthenticationChallenge, null)
                }
            }
        }
    }
}

private class TlsConnection(private val socket: Socket, private val selector: SelectorManager) : TcpConnection {
    override val input: ByteReadChannel = socket.openReadChannel()
    override val output: ByteWriteChannel = socket.openWriteChannel(autoFlush = false)
    override fun close() { runCatching { socket.close() }; runCatching { selector.close() } }
}

/** ktor's native TLS client does not verify the server certificate chain, which is what a Cast device needs. */
actual suspend fun openUnverifiedTls(host: String, port: Int, timeoutMs: Long): TcpConnection {
    val selector = SelectorManager(Dispatchers.IO)
    try {
        return withTimeout(timeoutMs) {
            val raw = aSocket(selector).tcp().connect(host, port)
            TlsConnection(raw.tls(Dispatchers.IO), selector)
        }
    } catch (e: Throwable) {
        selector.close(); throw e
    }
}

actual fun insecureTestAllowed(): Boolean = false
