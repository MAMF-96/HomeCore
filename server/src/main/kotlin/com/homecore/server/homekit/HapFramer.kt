package com.homecore.server.homekit

import java.io.ByteArrayOutputStream

/**
 * Encrypted HAP session framing after pair-verify: each frame is a 2-byte little-endian length, then the ChaCha20-Poly1305
 * ciphertext of up to [MAX_FRAME] bytes plus a 16-byte tag. The length is the AAD; the nonce is four zero bytes and the
 * 8-byte little-endian frame counter, separately for each direction.
 *
 * [readKey] decrypts what the peer sends, [writeKey] encrypts what this side sends. On the accessory, [readKey] is the
 * Control-Write-Encryption-Key (controller to accessory) and [writeKey] the Control-Read-Encryption-Key (accessory to
 * controller), HAP R2 section 6.5.2; a controller uses them the other way round.
 */
class HapFramer(private val readKey: ByteArray, private val writeKey: ByteArray) {
    private var readCount = 0L
    private var writeCount = 0L
    private val pending = ByteArrayOutputStream()

    fun seal(plain: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        var offset = 0
        do {
            val n = minOf(MAX_FRAME, plain.size - offset)
            val len = byteArrayOf((n and 0xff).toByte(), (n shr 8).toByte())
            out.write(len)
            out.write(HapCrypto.seal(writeKey, counterNonce(writeCount++), len, plain.copyOfRange(offset, offset + n)))
            offset += n
        } while (offset < plain.size)
        return out.toByteArray()
    }

    /** Feeds raw bytes from the socket and returns the decrypted plaintext of every complete frame; a partial frame waits. */
    fun feed(data: ByteArray): ByteArray {
        pending.write(data)
        val raw = pending.toByteArray()
        val plain = ByteArrayOutputStream()
        var i = 0
        while (raw.size - i >= 2) {
            val n = (raw[i].toInt() and 0xff) or ((raw[i + 1].toInt() and 0xff) shl 8)
            require(n <= MAX_FRAME) { "HAP frame too large" }
            if (raw.size - i - 2 < n + TAG) break
            val len = raw.copyOfRange(i, i + 2)
            val body = raw.copyOfRange(i + 2, i + 2 + n + TAG)
            val p = HapCrypto.open(readKey, counterNonce(readCount), len, body) ?: throw SecurityException("HAP frame authentication failed")
            readCount++
            plain.write(p)
            i += 2 + n + TAG
        }
        pending.reset()
        pending.write(raw, i, raw.size - i)
        return plain.toByteArray()
    }

    companion object {
        const val MAX_FRAME = 1024
        const val TAG = 16

        fun counterNonce(counter: Long): ByteArray {
            val nonce = ByteArray(12)
            for (i in 0 until 8) nonce[4 + i] = (counter ushr (8 * i)).toByte()
            return nonce
        }
    }
}
