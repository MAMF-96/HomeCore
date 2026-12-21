package com.homecore.server.backup

import java.io.EOFException
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/** A backup that cannot be read: wrong password, tampering, truncation, a limit hit. [code] is the WebSocket error code. */
class BackupException(val code: String, message: String) : Exception(message)

/**
 * Password-based encryption of backups: AES-256-GCM over 64 KiB chunks, key from PBKDF2-HMAC-SHA256.
 *
 * File: `"HCBKENC1"` | iterations (u32) | salt (16) | base IV (12) | chunks. A chunk is `length (u32)` followed by that many
 * bytes of ciphertext with the GCM tag. Each chunk has its own IV (the base IV with the chunk counter XORed into its last 8
 * bytes) and authenticates the header, its index and whether it is the last one, so a swapped, dropped, repeated or
 * truncated chunk fails, and so does a wrong password. Nothing is released as plaintext before its chunk verified, and memory
 * stays bounded however large the backup is.
 */
object BackupCrypto {
    private val MAGIC = "HCBKENC1".toByteArray(Charsets.US_ASCII)
    private const val SALT_BYTES = 16
    private const val IV_BYTES = 12
    private const val CHUNK = 64 * 1024
    private const val TAG_BYTES = 16
    /** PBKDF2 rounds for new backups (OWASP 2023 for PBKDF2-HMAC-SHA256). Each file stores its own count, so older backups (210 000) still open. */
    const val DEFAULT_ITERATIONS = 600_000
    private const val MAX_ITERATIONS = 5_000_000
    private const val HEADER_BYTES = 8 + 4 + SALT_BYTES + IV_BYTES

    /** True when [head] (the first bytes of a file) starts with the encrypted-backup magic. */
    fun isEncrypted(head: ByteArray): Boolean = head.size >= MAGIC.size && head.copyOf(MAGIC.size).contentEquals(MAGIC)

    private fun key(password: CharArray, salt: ByteArray, iterations: Int): SecretKeySpec {
        val spec = PBEKeySpec(password, salt, iterations, 256)
        try {
            return SecretKeySpec(SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded, "AES")
        } finally {
            spec.clearPassword()
        }
    }

    private fun iv(base: ByteArray, index: Long): ByteArray {
        val out = base.copyOf()
        for (i in 0 until 8) out[IV_BYTES - 1 - i] = (out[IV_BYTES - 1 - i].toInt() xor ((index ushr (8 * i)) and 0xff).toInt()).toByte()
        return out
    }

    private fun aad(header: ByteArray, index: Long, last: Boolean): ByteArray =
        ByteBuffer.allocate(header.size + 9).put(header).putLong(index).put(if (last) 1 else 0).array()

    /** Wraps [out] so everything written to it is encrypted with [password]; close it to write the final chunk. */
    fun encrypt(out: OutputStream, password: CharArray, iterations: Int = DEFAULT_ITERATIONS): OutputStream {
        val random = SecureRandom()
        val salt = ByteArray(SALT_BYTES).also(random::nextBytes)
        val baseIv = ByteArray(IV_BYTES).also(random::nextBytes)
        val header = ByteBuffer.allocate(HEADER_BYTES).put(MAGIC).putInt(iterations).put(salt).put(baseIv).array()
        out.write(header)
        val key = key(password, salt, iterations)
        return object : OutputStream() {
            private val buf = ByteArray(CHUNK)
            private var n = 0
            private var index = 0L
            private var closed = false

            override fun write(b: Int) { write(byteArrayOf(b.toByte()), 0, 1) }

            override fun write(b: ByteArray, off: Int, len: Int) {
                var o = off
                var left = len
                while (left > 0) {
                    // A full buffer is only flushed when more data follows, so the last chunk is always the flagged one.
                    if (n == CHUNK) flush(last = false)
                    val c = minOf(left, CHUNK - n)
                    System.arraycopy(b, o, buf, n, c)
                    n += c; o += c; left -= c
                }
            }

            private fun flush(last: Boolean) {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BYTES * 8, iv(baseIv, index)))
                cipher.updateAAD(aad(header, index, last))
                val ct = cipher.doFinal(buf, 0, n)
                out.write(ByteBuffer.allocate(4).putInt(ct.size).array())
                out.write(ct)
                index++
                n = 0
            }

            override fun close() {
                if (closed) return
                closed = true
                flush(last = true)
                out.close()
            }
        }
    }

    /** Wraps [input] so reads return the decrypted bytes. A wrong password or any tampering throws [BackupException] (`bad_password` / `corrupt`). */
    fun decrypt(input: InputStream, password: CharArray): InputStream {
        val header = ByteArray(HEADER_BYTES)
        try {
            readFully(input, header)
        } catch (e: IOException) {
            throw BackupException("corrupt", "Not a HomeCore backup")
        }
        if (!isEncrypted(header)) throw BackupException("corrupt", "Not an encrypted HomeCore backup")
        val bb = ByteBuffer.wrap(header, 8, HEADER_BYTES - 8)
        val iterations = bb.getInt()
        if (iterations !in 1_000..MAX_ITERATIONS) throw BackupException("corrupt", "Unsupported backup")
        val salt = ByteArray(SALT_BYTES).also { bb.get(it) }
        val baseIv = ByteArray(IV_BYTES).also { bb.get(it) }
        val key = key(password, salt, iterations)
        return object : FilterInputStream(input) {
            private var plain = ByteArray(0)
            private var pos = 0
            private var index = 0L
            private var finished = false

            private fun fill(): Boolean {
                if (finished) return false
                val lenBytes = ByteArray(4)
                try { readFully(input, lenBytes) } catch (e: IOException) { throw BackupException("corrupt", "The backup is truncated") }
                val len = ByteBuffer.wrap(lenBytes).getInt()
                if (len < TAG_BYTES || len > CHUNK + TAG_BYTES) throw BackupException("corrupt", "The backup is damaged")
                val ct = ByteArray(len)
                try { readFully(input, ct) } catch (e: IOException) { throw BackupException("corrupt", "The backup is truncated") }
                // The last chunk is flagged in its AAD; try "not last" first, which is the common case, then "last".
                val decoded = open(ct, last = false) ?: open(ct, last = true)?.also {
                    finished = true
                    if (input.read() != -1) throw BackupException("corrupt", "The backup has data after its end")
                }
                if (decoded == null) throw BackupException(if (index == 0L) "bad_password" else "corrupt", if (index == 0L) "Wrong password or damaged backup" else "The backup was modified or is damaged")
                index++
                plain = decoded
                pos = 0
                return true
            }

            private fun open(ct: ByteArray, last: Boolean): ByteArray? = try {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BYTES * 8, iv(baseIv, index)))
                cipher.updateAAD(aad(header, index, last))
                cipher.doFinal(ct)
            } catch (e: GeneralSecurityException) { null }

            override fun read(): Int {
                val one = ByteArray(1)
                return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (len == 0) return 0
                while (pos >= plain.size) if (!fill()) return -1
                val c = minOf(len, plain.size - pos)
                System.arraycopy(plain, pos, b, off, c)
                pos += c
                return c
            }

            override fun close() { input.close() }
        }
    }

    private fun readFully(input: InputStream, into: ByteArray) {
        var o = 0
        while (o < into.size) {
            val r = input.read(into, o, into.size - o)
            if (r < 0) throw EOFException()
            o += r
        }
    }
}
