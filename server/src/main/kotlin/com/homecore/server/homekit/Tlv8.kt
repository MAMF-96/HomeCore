package com.homecore.server.homekit

import java.io.ByteArrayOutputStream

/**
 * TLV8 (HAP pairing messages): a sequence of `type`, `length` (0-255) and value. Values longer than 255 bytes are sent as
 * consecutive fragments of the same type; [decode] joins them again.
 */
object Tlv8 {
    const val METHOD = 0x00
    const val IDENTIFIER = 0x01
    const val SALT = 0x02
    const val PUBLIC_KEY = 0x03
    const val PROOF = 0x04
    const val ENCRYPTED_DATA = 0x05
    const val STATE = 0x06
    const val ERROR = 0x07
    const val SIGNATURE = 0x0A

    const val ERR_UNKNOWN = 0x01
    const val ERR_AUTHENTICATION = 0x02
    const val ERR_BACKOFF = 0x03
    const val ERR_MAX_PEERS = 0x04
    const val ERR_MAX_TRIES = 0x05
    const val ERR_UNAVAILABLE = 0x06
    const val ERR_BUSY = 0x07

    fun encode(items: List<Pair<Int, ByteArray>>): ByteArray {
        val out = ByteArrayOutputStream()
        for ((type, value) in items) {
            if (value.isEmpty()) {
                out.write(type); out.write(0)
                continue
            }
            var offset = 0
            while (offset < value.size) {
                val len = minOf(255, value.size - offset)
                out.write(type); out.write(len); out.write(value, offset, len)
                offset += len
            }
        }
        return out.toByteArray()
    }

    /** Decodes [bytes]; a malformed or truncated message is an [IllegalArgumentException]. */
    fun decode(bytes: ByteArray): Map<Int, ByteArray> {
        val values = LinkedHashMap<Int, ByteArrayOutputStream>()
        var i = 0
        var lastType = -1
        var lastLen = 0
        while (i < bytes.size) {
            require(i + 2 <= bytes.size) { "truncated TLV8" }
            val type = bytes[i].toInt() and 0xff
            val len = bytes[i + 1].toInt() and 0xff
            require(i + 2 + len <= bytes.size) { "truncated TLV8 value" }
            val buf = if (type == lastType && lastLen == 255) values.getValue(type) else values.getOrPut(type) { ByteArrayOutputStream() }
            buf.write(bytes, i + 2, len)
            lastType = type
            lastLen = len
            i += 2 + len
        }
        return values.mapValues { it.value.toByteArray() }
    }
}
