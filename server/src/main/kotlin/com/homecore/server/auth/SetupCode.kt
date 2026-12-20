package com.homecore.server.auth

import com.homecore.server.storage.writeSecretFile
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * One-time setup code for onboarding. While no user exists the server issues a random code, writes it to a `0600`
 * file in the data directory and prints the file's path; onboarding must present the code (`setup_code`). The code
 * is only kept as a SHA-256 digest in memory, and [discard] removes both the digest and the file once the owner exists.
 */
class SetupCode private constructor(private var digest: String?, val file: Path?) {

    /** True while the code can still be used. */
    @Synchronized
    fun isActive(): Boolean = digest != null

    /** Constant-time comparison; separators and case do not matter. Always false after [discard]. */
    @Synchronized
    fun matches(candidate: String?): Boolean {
        val expected = digest ?: return false
        if (candidate.isNullOrBlank() || candidate.length > 64) return false
        val actual = AuthService.sha256Hex(PairingService.normalize(candidate))
        return MessageDigest.isEqual(actual.toByteArray(), expected.toByteArray())
    }

    /** Forgets the code and deletes its file. */
    @Synchronized
    fun discard() {
        digest = null
        file?.let { Files.deleteIfExists(it) }
    }

    /** A freshly issued code: [code] is what the operator types (print it only to a terminal); [setup] holds the digest. */
    data class Issued(val code: String, val setup: SetupCode)

    companion object {
        const val FILE_NAME = "setup_code.txt"

        /** A holder for a code the operator already has (tests, or a deployment that sets its own): written to [file]. */
        fun of(code: String, file: Path? = null): SetupCode {
            file?.let { writeSecretFile(it, code) }
            return SetupCode(AuthService.sha256Hex(PairingService.normalize(code)), file)
        }

        private const val CODE_LENGTH = 12
        private const val ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"

        /** Generates a code, writes it to [file] (`0600`) and returns it with the holder. */
        fun issue(file: Path, random: SecureRandom = SecureRandom()): Issued {
            val chars = CharArray(CODE_LENGTH) { ALPHABET[random.nextInt(ALPHABET.length)] }
            val raw = String(chars)
            val code = raw.chunked(4).joinToString("-")
            writeSecretFile(file, code)
            return Issued(code, SetupCode(AuthService.sha256Hex(raw), file))
        }
    }
}
