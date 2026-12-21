package com.homecore.server.auth

import com.homecore.server.storage.writeSecretFile
import java.nio.file.Files
import java.nio.file.Path
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Who this server is, so an app can tell it from an impostor at an address it merely hopes is the server.
 *
 * The server holds a random instance id and a 32-byte master key (file `identity.key`, `0600`, never part of a backup). When an app
 * pairs, or first connects with a token, it is given the instance id, a random key id and a per-key secret
 * (`HMAC(master, "pair:" + keyId)`). Later, before the app switches to another address of the server, it sends a fresh nonce
 * to `POST /api/identity/challenge` and checks the answer `HMAC(secret, "homecore-identity-v1|" + instanceId + "|" + nonce)`.
 * The master key never leaves the server and a key id's secret says nothing about another's. The app's token is never sent
 * to an address that did not pass.
 */
class ServerIdentity private constructor(val instanceId: String, private val master: ByteArray) {
    private val random = SecureRandom()

    /** A new random key id for one app installation. */
    fun newKeyId(): String = hex(ByteArray(16).also(random::nextBytes))

    /** The secret of [keyId] (hex), shared with the app that was enrolled under it. */
    fun secretFor(keyId: String): String = hex(hmac(master, "pair:$keyId".toByteArray(Charsets.UTF_8)))

    /** The answer to a challenge: proves knowledge of [keyId]'s secret and binds the answer to this instance and [nonce]. */
    fun respond(keyId: String, nonce: String): String =
        hex(hmac(secretFor(keyId).toByteArray(Charsets.UTF_8), message(instanceId, nonce)))

    companion object {
        fun message(instanceId: String, nonce: String): ByteArray = "homecore-identity-v1|$instanceId|$nonce".toByteArray(Charsets.UTF_8)

        val KEY_ID = Regex("[0-9a-f]{32}")
        val NONCE = Regex("[A-Za-z0-9_\\-]{16,128}")

        /** A throw-away identity (tests, servers without a data directory). */
        fun ephemeral(): ServerIdentity = create()

        /** Reads [file] or creates it (`0600`). A damaged file is replaced: apps then enroll again. */
        fun load(file: Path): ServerIdentity {
            if (Files.isRegularFile(file)) {
                val lines = runCatching { Files.readAllLines(file) }.getOrNull().orEmpty().map { it.trim() }.filter { it.isNotEmpty() }
                if (lines.size >= 2 && lines[0].matches(Regex("[0-9a-f]{32}")) && lines[1].matches(Regex("[0-9a-f]{64}"))) {
                    return ServerIdentity(lines[0], unhex(lines[1]))
                }
            }
            val id = create()
            writeSecretFile(file, id.instanceId + "\n" + hex(id.master))
            return id
        }

        private fun create(): ServerIdentity {
            val r = SecureRandom()
            return ServerIdentity(hex(ByteArray(16).also(r::nextBytes)), ByteArray(32).also(r::nextBytes))
        }

        private fun hmac(key: ByteArray, data: ByteArray): ByteArray =
            Mac.getInstance("HmacSHA256").also { it.init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(data)

        private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
        private fun unhex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }
}
