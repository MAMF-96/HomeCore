package com.homecore.smarthome.integration.net

import io.ktor.client.HttpClient

actual fun createPinnedHttpClient(policy: TlsPinPolicy): HttpClient =
    throw UnsupportedOperationException("Certificate pinning needs a native app; browsers cannot talk to a Hue bridge directly")

actual suspend fun openUnverifiedTls(host: String, port: Int, timeoutMs: Long): TcpConnection =
    throw UnsupportedOperationException(RAW_TCP_UNSUPPORTED_MESSAGE)

actual suspend fun udpExchange(payload: ByteArray, host: String, port: Int, windowMs: Long, maxReplies: Int, maxSize: Int): List<UdpReply> = emptyList()
actual fun insecureTestAllowed(): Boolean = false
