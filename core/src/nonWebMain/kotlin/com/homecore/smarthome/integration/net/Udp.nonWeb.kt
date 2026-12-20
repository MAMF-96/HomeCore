package com.homecore.smarthome.integration.net

import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.Datagram
import io.ktor.network.sockets.InetSocketAddress
import io.ktor.network.sockets.aSocket
import io.ktor.utils.io.core.buildPacket
import io.ktor.utils.io.core.writeFully
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withTimeoutOrNull
import io.ktor.utils.io.core.readBytes

actual suspend fun udpExchange(payload: ByteArray, host: String, port: Int, windowMs: Long, maxReplies: Int, maxSize: Int): List<UdpReply> {
    val selector = SelectorManager(Dispatchers.IO)
    val replies = ArrayList<UdpReply>()
    try {
        aSocket(selector).udp().bind(InetSocketAddress("0.0.0.0", 0)).use { socket ->
            val target = InetSocketAddress(host, port)
            repeat(2) { socket.send(Datagram(buildPacket { writeFully(payload) }, target)) }
            withTimeoutOrNull(windowMs) {
                while (replies.size < maxReplies) {
                    val d = socket.receive()
                    val bytes = d.packet.readBytes()
                    if (bytes.size > maxSize) continue
                    val from = (d.address as? InetSocketAddress)?.hostname ?: continue
                    replies += UdpReply(from, bytes)
                }
            }
        }
    } finally {
        selector.close()
    }
    return replies
}
