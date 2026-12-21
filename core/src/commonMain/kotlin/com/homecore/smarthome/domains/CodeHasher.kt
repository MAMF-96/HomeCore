package com.homecore.smarthome.domains

import com.homecore.smarthome.integration.camera.toHex
import com.homecore.smarthome.platform.secureRandomBytes
import com.homecore.smarthome.system.IdentityProof

/**
 * Salted PBKDF2-HMAC-SHA256 for alarm and lock codes (`pbkdf2$<iterations>$<salt hex>$<hash hex>`). Codes are short,
 * so the real protection is the online lockout ([ManualAlarm]); hashing keeps them out of storage, backups and APIs.
 */
object CodeHasher {
    /** Iterations for new hashes; a stored hash keeps the count it was made with (see [verify]). */
    const val ITERATIONS = 100_000

    fun hash(code: String, iterations: Int = ITERATIONS, salt: ByteArray = secureRandomBytes(16)): String =
        "pbkdf2$$iterations$${salt.toHex()}$${derive(code, salt, iterations).toHex()}"

    fun verify(code: String, stored: String): Boolean {
        val parts = stored.split('$')
        if (parts.size != 4 || parts[0] != "pbkdf2") return false
        val iterations = parts[1].toIntOrNull()?.takeIf { it in 1..1_000_000 } ?: return false
        val salt = parts[2].hexToBytesOrNull() ?: return false
        val want = parts[3]
        val got = derive(code, salt, iterations).toHex()
        var diff = want.length xor got.length
        for (i in got.indices) diff = diff or (got[i].code xor (want.getOrNull(i)?.code ?: 0))
        return diff == 0
    }

    private fun derive(code: String, salt: ByteArray, iterations: Int): ByteArray {
        val key = code.encodeToByteArray()
        var u = IdentityProof.hmacSha256(key, salt + byteArrayOf(0, 0, 0, 1))
        val out = u.copyOf()
        repeat(iterations - 1) {
            u = IdentityProof.hmacSha256(key, u)
            for (i in out.indices) out[i] = (out[i].toInt() xor u[i].toInt()).toByte()
        }
        return out
    }

    private fun String.hexToBytesOrNull(): ByteArray? {
        if (length % 2 != 0) return null
        return ByteArray(length / 2) { i -> substring(2 * i, 2 * i + 2).toIntOrNull(16)?.toByte() ?: return null }
    }
}
