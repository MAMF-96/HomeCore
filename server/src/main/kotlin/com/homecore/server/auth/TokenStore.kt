package com.homecore.server.auth

import com.homecore.smarthome.storage.KeyValueStore
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.util.Base64

/**
 * Long-lived access tokens. Only the SHA-256 of each token is persisted (`server.tokens.json` in the data dir); the raw
 * value is returned once, at creation, and never stored. [verify] compares digests in constant time and does not
 * stop at the first match, so timing does not reveal which token (or how many) is valid.
 */
class TokenStore(
    private val store: KeyValueStore,
    private val random: SecureRandom = SecureRandom(),
    private val now: () -> Instant = { Instant.now() },
) {
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }
    private var document: TokenDocument = load()

    /**
     * First start only: when no token exists, creates the `owner` token and returns its raw value (print it once,
     * the server keeps only the hash). Returns null when tokens already exist.
     */
    @Synchronized
    fun bootstrapOwner(): String? {
        if (document.tokens.isNotEmpty()) return null
        return create(OWNER_NAME)
    }

    @Synchronized
    fun create(name: String): String {
        val raw = newRawToken()
        val record = TokenRecord(name = name, sha256 = sha256Hex(raw), createdAt = now().toString())
        document = TokenDocument(document.tokens + record)
        store.write(KEY, json.encodeToString(TokenDocument.serializer(), document))
        return raw
    }

    /** True when [presented] matches a stored token. Null, blank or unknown values are rejected. */
    @Synchronized
    fun verify(presented: String?): Boolean {
        if (presented.isNullOrBlank()) return false
        val digest = sha256Hex(presented).toByteArray(StandardCharsets.US_ASCII)
        var matched = false
        for (token in document.tokens) {
            if (MessageDigest.isEqual(digest, token.sha256.toByteArray(StandardCharsets.US_ASCII))) matched = true
        }
        return matched
    }

    @Synchronized
    fun count(): Int = document.tokens.size

    private fun load(): TokenDocument {
        val raw = store.read(KEY) ?: return TokenDocument()
        return try {
            json.decodeFromString(TokenDocument.serializer(), raw)
        } catch (e: SerializationException) {
            throw IllegalStateException(
                "Token file '$KEY.json' in the data directory is corrupt. Fix or delete it (deleting invalidates " +
                    "all tokens and creates a new owner token on the next start).", e,
            )
        }
    }

    private fun newRawToken(): String {
        val bytes = ByteArray(32).also(random::nextBytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    companion object {
        const val OWNER_NAME = "owner"
        private const val KEY = "server.tokens"

        fun sha256Hex(raw: String): String =
            MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(StandardCharsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
    }
}

@Serializable
internal data class TokenRecord(val name: String, val sha256: String, val createdAt: String)

@Serializable
internal data class TokenDocument(val tokens: List<TokenRecord> = emptyList())
