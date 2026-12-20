package com.homecore.server.auth

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * Password hashing with PBKDF2-HMAC-SHA256 (JDK only, no native code), [ITERATIONS] rounds, a 16-byte random salt per
 * password and a 256-bit derived key. Encoded as `pbkdf2-sha256$<iterations>$<salt b64>$<hash b64>` so the iteration
 * count can be raised later without breaking stored hashes.
 */
object Passwords {
    /** OWASP 2023 minimum for PBKDF2-HMAC-SHA256. */
    const val ITERATIONS = 310_000
    private const val SALT_BYTES = 16
    private const val KEY_BITS = 256
    private const val SCHEME = "pbkdf2-sha256"
    private val random = SecureRandom()

    fun hash(password: String, iterations: Int = ITERATIONS): String {
        require(iterations >= ITERATIONS) { "PBKDF2 needs at least $ITERATIONS iterations" }
        val salt = ByteArray(SALT_BYTES).also(random::nextBytes)
        val derived = derive(password, salt, iterations)
        val b64 = Base64.getEncoder().withoutPadding()
        return "$SCHEME$$iterations$${b64.encodeToString(salt)}$${b64.encodeToString(derived)}"
    }

    /** Constant-time check of [password] against an [encoded] hash. Malformed hashes never verify. */
    fun verify(password: String, encoded: String): Boolean {
        val parts = encoded.split('$')
        if (parts.size != 4 || parts[0] != SCHEME) return false
        val iterations = parts[1].toIntOrNull()?.takeIf { it in ITERATIONS..10_000_000 } ?: return false
        val salt = runCatching { Base64.getDecoder().decode(parts[2]) }.getOrNull() ?: return false
        val expected = runCatching { Base64.getDecoder().decode(parts[3]) }.getOrNull() ?: return false
        return MessageDigest.isEqual(expected, derive(password, salt, iterations))
    }

    /** A valid hash of a random value: verified against when a username is unknown, so timing does not reveal it. */
    val DUMMY_HASH: String by lazy { hash(java.util.UUID.randomUUID().toString()) }

    private fun derive(password: String, salt: ByteArray, iterations: Int): ByteArray {
        val spec = PBEKeySpec(password.toCharArray(), salt, iterations, KEY_BITS)
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }
}
