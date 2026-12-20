package com.homecore.server.auth

import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.time.Duration
import java.time.Instant

/** A started pairing: show [payload] as a QR code, or let the user type [code]. */
data class PairingOffer(val code: String, val payload: String, val expiresAt: Instant)

/**
 * QR pairing. An admin starts a pairing and gets a one-time [PairingOffer] valid [ttl] (5 minutes); a new device
 * claims it with the code and receives a long-lived token for the admin who started it (or the user they chose).
 * Codes are single use, compared by hash, and claims are rate limited by the caller (see the REST route).
 */
class PairingService(
    private val auth: AuthService,
    private val ttl: Duration = Duration.ofMinutes(5),
    private val now: () -> Instant = { Instant.now() },
    private val random: SecureRandom = SecureRandom(),
) {
    private data class Pending(val principal: Principal, val expiresAt: Instant)

    private val pending = HashMap<String, Pending>()
    private val claiming = HashSet<String>()

    @Synchronized
    fun start(principal: Principal, host: String, port: Int): PairingOffer {
        val t = now()
        pending.values.removeIf { it.expiresAt.isBefore(t) }
        // Bound memory: at most 20 open offers; the oldest goes first.
        while (pending.size >= MAX_OPEN) pending.remove(pending.minBy { it.value.expiresAt }.key)
        val code = newCode()
        val expiresAt = t.plus(ttl)
        pending[AuthService.sha256Hex(normalize(code))] = Pending(principal, expiresAt)
        val payload = "homecore://pair?host=${enc(host)}&port=$port&code=${enc(code)}"
        return PairingOffer(code, payload, expiresAt)
    }

    /**
     * Exchanges [code] for a long-lived token named after [deviceName], acting with [role] (default `user`, at most the
     * starter's own role) and valid [TOKEN_LIFESPAN_DAYS] days. The code is used up only once the token exists: a
     * failed claim (say, the user's token cap was reached) leaves the code valid. Throws [AuthException] otherwise.
     */
    fun claim(code: String, deviceName: String, role: Role = Role.USER): String {
        val key = AuthService.sha256Hex(normalize(code))
        val entry = synchronized(this) {
            val found = pending[key]
            if (found == null || found.expiresAt.isBefore(now())) {
                pending.remove(key)
                throw AuthException("invalid_code", "Invalid or expired pairing code")
            }
            // Only one claim at a time per code, so two devices cannot both get a token from one code.
            if (!claiming.add(key)) throw AuthException("invalid_code", "Invalid or expired pairing code")
            found
        }
        try {
            if (!role.isAtMost(entry.principal.role)) {
                throw AuthException("forbidden", "A paired device cannot get a higher role than the admin who started the pairing")
            }
            val name = "Paired: " + deviceName.trim().take(64).ifEmpty { "device" } + " (" + now().toString().take(19) + ")"
            val token = auth.createLongLivedToken(entry.principal, name, lifespanDays = TOKEN_LIFESPAN_DAYS, role = role)
            synchronized(this) { pending.remove(key) }
            return token
        } finally {
            synchronized(this) { claiming.remove(key) }
        }
    }

    private fun newCode(): String {
        val chars = CharArray(CODE_LENGTH) { ALPHABET[random.nextInt(ALPHABET.length)] }
        return String(chars, 0, 4) + "-" + String(chars, 4, 4)
    }

    companion object {
        private const val MAX_OPEN = 20
        const val TOKEN_LIFESPAN_DAYS = 365
        private const val CODE_LENGTH = 8
        /** Crockford base32 without I, L, O, U: easy to type, ~40 bits per code. */
        private const val ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"

        /** Case, spaces and dashes do not matter when typing a code. */
        fun normalize(code: String): String = code.uppercase().filter { it.isLetterOrDigit() }

        private fun enc(value: String) = URLEncoder.encode(value, StandardCharsets.UTF_8)
    }
}
