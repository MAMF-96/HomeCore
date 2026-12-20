package com.homecore.smarthome.integration.net

actual class TcpConnector actual constructor() {
    actual suspend fun connect(host: String, port: Int): TcpConnection =
        throw UnsupportedOperationException(RAW_TCP_UNSUPPORTED_MESSAGE)

    actual fun close() = Unit
}

actual val platformSupportsLocalHub: Boolean = false
