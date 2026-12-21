package com.homecore.server.auth

import com.homecore.smarthome.storage.KeyValueStore
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

@Serializable
enum class Role {
    @SerialName("owner") OWNER,
    @SerialName("admin") ADMIN,
    @SerialName("user") USER;

    val isAdmin: Boolean get() = this == OWNER || this == ADMIN
    val wire: String get() = name.lowercase()

    /** True when this role is no more privileged than [other] (owner > admin > user). */
    fun isAtMost(other: Role): Boolean = ordinal >= other.ordinal

    companion object {
        fun parse(value: String?): Role? = entries.firstOrNull { it.wire == value?.lowercase() }

        /** The less privileged of two roles. */
        fun weakest(a: Role, b: Role): Role = if (a.isAtMost(b)) a else b
    }
}

@Serializable
data class User(
    val id: String,
    val username: String,
    val name: String,
    val role: Role,
    val passwordHash: String,
    val createdAt: String,
    val active: Boolean = true,
)

@Serializable
enum class RefreshTokenKind {
    @SerialName("normal") NORMAL,
    @SerialName("long_lived") LONG_LIVED,
}

/**
 * A refresh token (password / code grant) or a long-lived access token. Only the SHA-256 of the value is stored.
 * [role] caps what a long-lived token may do (a paired phone is a `user` unless the starter chose otherwise); null
 * means the user's own role. [lastUsedAt] drives the idle expiry of refresh tokens.
 */
@Serializable
data class RefreshTokenRecord(
    val id: String,
    val userId: String,
    val sha256: String,
    val kind: RefreshTokenKind,
    val clientId: String? = null,
    val clientName: String? = null,
    val createdAt: String,
    /** Long-lived tokens only: expiry (ISO instant). */
    val expiresAt: String? = null,
    val role: Role? = null,
    val lastUsedAt: String? = null,
)

/** A token as listed to its owner: never the secret, never the hash. */
data class TokenInfo(
    val id: String,
    val kind: String,
    val userId: String,
    val name: String?,
    val clientId: String?,
    val role: Role?,
    val createdAt: String,
    val lastUsedAt: String?,
    val expiresAt: String?,
)

@Serializable
internal data class AuthDocument(
    val version: Int = 1,
    val users: List<User> = emptyList(),
    val refreshTokens: List<RefreshTokenRecord> = emptyList(),
)

/** Who a request or WebSocket connection acts as. [legacyOwner] marks the owner token from `server.tokens.json`. */
data class Principal(
    val userId: String,
    val name: String,
    val role: Role,
    val username: String? = null,
    val legacyOwner: Boolean = false,
) {
    val isAdmin: Boolean get() = role.isAdmin
}

/** Result of a successful `/auth/token` grant. [refreshToken] is null for the refresh grant (it is not rotated). */
data class TokenGrant(val accessToken: String, val expiresIn: Long, val refreshToken: String?)

class AuthException(val code: String, message: String) : Exception(message)

/**
 * Users, passwords, access / refresh / long-lived tokens.
 *
 * - Users and refresh tokens are persisted in `server.auth.json` (password hashes PBKDF2, token SHA-256 only).
 * - Access tokens are random opaque strings valid [accessTokenTtl] (30 min), kept in memory only: after a restart
 *   clients use their refresh token again, as with any expired access token.
 * - Refresh tokens expire after [refreshIdleTtl] without use (90 days).
 * - The owner tokens of [legacyTokens] (`server.tokens.json`, M0.3) keep working and act as the owner.
 * - Every revocation (and every token that stops being valid by revocation) is announced to the listeners added with
 *   [addRevocationListener], with the SHA-256 digests of the affected tokens. WebSocket sessions use it to close.
 * - Persist-before-mutate: a failed write leaves both the file and the memory as they were.
 */
class AuthService(
    private val store: KeyValueStore,
    val legacyTokens: TokenStore,
    private val accessTokenTtl: Duration = Duration.ofMinutes(30),
    private val refreshIdleTtl: Duration = Duration.ofDays(90),
    private val now: () -> Instant = { Instant.now() },
    private val random: SecureRandom = SecureRandom(),
) {
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true; encodeDefaults = true }
    private var document: AuthDocument = load()

    private data class AccessGrant(val userId: String, val refreshTokenId: String, val expiresAt: Instant)
    private data class AuthCode(val userId: String, val clientId: String?, val expiresAt: Instant)

    /** sha256(access token) → grant. */
    private val accessTokens = HashMap<String, AccessGrant>()
    private val authCodes = HashMap<String, AuthCode>()
    private val signInFailures = FailureBackoff(now = { now().toEpochMilli() })
    private val revocationListeners = CopyOnWriteArrayList<(Set<String>) -> Unit>()

    init {
        // Hash the dummy password now, not on the first unknown username (which would show up as a timing difference).
        Passwords.DUMMY_HASH
    }

    /** Called with the SHA-256 digests of tokens that were just revoked. */
    fun addRevocationListener(listener: (Set<String>) -> Unit) {
        revocationListeners += listener
    }

    // ------------------------------------------------------------------ users

    @Synchronized
    fun hasUsers(): Boolean = document.users.isNotEmpty()

    @Synchronized
    fun users(): List<User> = document.users

    @Synchronized
    fun user(id: String): User? = document.users.firstOrNull { it.id == id }

    /**
     * Onboarding: creates the owner. Only allowed while no user exists; returns an authorization code the client
     * exchanges at `/auth/token` (`grant_type=authorization_code`), as Home Assistant does.
     */
    fun onboard(name: String, username: String, password: String, clientId: String?): String {
        val hash = Passwords.hash(validatePassword(password)) // slow: outside the lock
        synchronized(this) {
            if (document.users.isNotEmpty()) throw AuthException("onboarding_done", "Onboarding is already done")
            val user = newUser(name, username, Role.OWNER, hash)
            persist(document.copy(users = listOf(user)))
            return newAuthCode(user.id, clientId)
        }
    }

    /** Admin operation: adds a user. The owner role cannot be given (there is exactly one owner). */
    fun createUser(name: String, username: String, password: String, role: Role): User {
        if (role == Role.OWNER) throw AuthException("invalid_format", "There is only one owner")
        val hash = Passwords.hash(validatePassword(password))
        synchronized(this) {
            val user = newUser(name, username, role, hash)
            persist(document.copy(users = document.users + user))
            return user
        }
    }

    /**
     * After a restore: every refresh token, long-lived token and owner token that came with the restored data is revoked, so
     * a token that existed when the backup was taken (and may since have leaked or been revoked) does not come back to life.
     * Users and their passwords stay: the owner signs in with the password. Returns how many tokens were revoked.
     */
    @Synchronized
    fun invalidateAllTokens(): Int {
        val revoked = HashSet<String>()
        document.refreshTokens.mapTo(revoked) { it.sha256 }
        revoked += accessTokens.keys
        val count = document.refreshTokens.size
        persist(document.copy(refreshTokens = emptyList()))
        accessTokens.clear()
        val legacy = legacyTokens.clear()
        revoked += legacy
        notifyRevoked(revoked)
        return count + legacy.size
    }

    /**
     * What differs between the users of [previousDocument] (the `server.auth.json` text from before a restore; null when there
     * was none) and the current ones: added, removed, role changed, enabled/disabled, password changed. For the admin's repair issue.
     */
    @Synchronized
    fun describeUserChanges(previousDocument: String?): List<String> {
        val before = previousDocument?.let { runCatching { json.decodeFromString(AuthDocument.serializer(), it).users }.getOrNull() }.orEmpty().associateBy { it.id }
        val now = document.users.associateBy { it.id }
        val out = ArrayList<String>()
        for ((id, u) in now) {
            val old = before[id]
            when {
                old == null -> out += "${u.username}: added as ${u.role.wire}"
                old.role != u.role -> out += "${u.username}: role ${old.role.wire} -> ${u.role.wire}"
                old.active != u.active -> out += "${u.username}: ${if (u.active) "enabled" else "disabled"}"
                old.passwordHash != u.passwordHash -> out += "${u.username}: password changed"
            }
        }
        before.filterKeys { it !in now }.values.forEach { out += "${it.username}: removed" }
        return out
    }

    // ------------------------------------------------------------------ grants

    /**
     * `grant_type=password`. Unknown users cost the same PBKDF2 work as wrong passwords. Failures are counted per
     * username: after five in a row the name is blocked with exponential backoff (up to 15 minutes).
     */
    fun passwordGrant(username: String, password: String, clientId: String?): TokenGrant {
        val name = normalizeUsername(username)
        if (signInFailures.isBlocked(name)) throw AuthException("too_many_attempts", "Too many failed sign-ins, try again later")
        val user = synchronized(this) { document.users.firstOrNull { it.username == name } }
        val ok = Passwords.verify(password, user?.passwordHash ?: Passwords.DUMMY_HASH)
        if (user == null || !ok || !user.active) {
            signInFailures.recordFailure(name)
            throw AuthException("invalid_grant", "Invalid username or password")
        }
        signInFailures.reset(name)
        synchronized(this) { return issueRefreshAndAccess(user, clientId) }
    }

    /** `grant_type=authorization_code` (the code from onboarding). Single use, 10 minutes. */
    @Synchronized
    fun codeGrant(code: String, clientId: String?): TokenGrant {
        val key = sha256Hex(code)
        val entry = authCodes.remove(key)
        if (entry == null || entry.expiresAt.isBefore(now()) || (entry.clientId != null && entry.clientId != clientId)) {
            throw AuthException("invalid_grant", "Invalid or expired code")
        }
        val user = document.users.firstOrNull { it.id == entry.userId && it.active }
            ?: throw AuthException("invalid_grant", "Invalid or expired code")
        return issueRefreshAndAccess(user, clientId)
    }

    /**
     * `grant_type=refresh_token`: a new access token for a valid refresh token (the refresh token is kept). A refresh
     * token unused for [refreshIdleTtl] is removed and refused.
     */
    @Synchronized
    fun refreshGrant(refreshToken: String, clientId: String?): TokenGrant {
        val record = findToken(refreshToken, RefreshTokenKind.NORMAL)
        if (record == null || (record.clientId != null && record.clientId != clientId)) {
            throw AuthException("invalid_grant", "Invalid refresh token")
        }
        val t = now()
        val lastUse = record.lastUsedAt?.let { runCatching { Instant.parse(it) }.getOrNull() }
            ?: runCatching { Instant.parse(record.createdAt) }.getOrDefault(t)
        if (lastUse.plus(refreshIdleTtl).isBefore(t)) {
            revokeRecord(record)
            throw AuthException("invalid_grant", "Refresh token expired")
        }
        val user = document.users.firstOrNull { it.id == record.userId && it.active }
            ?: throw AuthException("invalid_grant", "Invalid refresh token")
        persist(document.copy(refreshTokens = document.refreshTokens.map {
            if (it.id == record.id) it.copy(lastUsedAt = t.toString()) else it
        }))
        return TokenGrant(issueAccess(user.id, record.id), accessTokenTtl.seconds, null)
    }

    /**
     * Revokes a token by its value: a refresh or long-lived token (and every access token issued from it), or an access
     * token. Unknown tokens are ignored.
     */
    @Synchronized
    fun revoke(token: String) {
        val revoked = HashSet<String>()
        findToken(token, null)?.let { record -> revoked += revokeRecord(record) }
        val digest = sha256Hex(token)
        if (accessTokens.remove(digest) != null) revoked += digest
        notifyRevoked(revoked)
    }

    /**
     * Revokes the token with [tokenId] (from [listTokens]). A user may revoke their own tokens; the owner may revoke any.
     */
    @Synchronized
    fun revokeToken(principal: Principal, tokenId: String) {
        val record = document.refreshTokens.firstOrNull { it.id == tokenId }
        if (record != null) {
            if (record.userId != principal.userId && principal.role != Role.OWNER) {
                throw AuthException("unauthorized", "You can only revoke your own tokens")
            }
            notifyRevoked(revokeRecord(record))
            return
        }
        val legacy = legacyTokens.list().firstOrNull { it.id == tokenId } ?: throw AuthException("not_found", "Token not found")
        if (principal.role != Role.OWNER) throw AuthException("unauthorized", "Only the owner can revoke the owner tokens")
        val digest = legacyTokens.remove(legacy.id) ?: throw AuthException("not_found", "Token not found")
        notifyRevoked(setOf(digest))
    }

    /** Tokens the principal may see: an owner sees all of them, anyone else their own. Never secrets. */
    @Synchronized
    fun listTokens(principal: Principal): List<TokenInfo> {
        val all = principal.role == Role.OWNER
        val stored = document.refreshTokens
            .filter { all || it.userId == principal.userId }
            .map { record ->
                TokenInfo(
                    id = record.id,
                    kind = if (record.kind == RefreshTokenKind.LONG_LIVED) "long_lived" else "refresh",
                    userId = record.userId,
                    name = record.clientName,
                    clientId = record.clientId,
                    role = record.role,
                    createdAt = record.createdAt,
                    lastUsedAt = record.lastUsedAt,
                    expiresAt = record.expiresAt,
                )
            }
        val legacy = if (all) legacyTokens.list().map {
            TokenInfo(it.id, "legacy", LEGACY_OWNER_ID, it.name, null, Role.OWNER, it.createdAt, null, null)
        } else emptyList()
        return stored + legacy
    }

    /**
     * A long-lived access token for [principal] (HA `auth/long_lived_access_token`). [role] caps the token below the
     * principal's own role and must not be more privileged than the principal ([Role.isAtMost]). The legacy owner's
     * owner-role tokens are stored with the legacy tokens; scoped ones are stored like any other token.
     */
    @Synchronized
    fun createLongLivedToken(principal: Principal, clientName: String, lifespanDays: Int = 3650, role: Role? = null): String {
        val name = clientName.trim().take(100).ifEmpty { "token" }
        if (role != null && !role.isAtMost(principal.role)) throw AuthException("forbidden", "A token cannot be more powerful than its creator")
        if (principal.legacyOwner && (role == null || role == Role.OWNER)) {
            if (legacyTokens.count() >= MAX_LONG_LIVED_TOKENS) throw AuthException("too_many_tokens", "Too many long-lived tokens (max $MAX_LONG_LIVED_TOKENS)")
            return legacyTokens.create(name)
        }
        val ownerId = if (principal.legacyOwner) LEGACY_OWNER_ID else principal.userId
        if (!principal.legacyOwner && document.users.none { it.id == ownerId && it.active }) throw AuthException("not_found", "User not found")
        val existing = document.refreshTokens.filter { it.userId == ownerId && it.kind == RefreshTokenKind.LONG_LIVED }
        if (existing.size >= MAX_LONG_LIVED_TOKENS) throw AuthException("too_many_tokens", "Too many long-lived tokens (max $MAX_LONG_LIVED_TOKENS)")
        if (existing.any { it.clientName == name }) throw AuthException("invalid_format", "A long-lived token named '$name' already exists")
        val raw = newSecret()
        val now = now()
        val record = RefreshTokenRecord(
            id = UUID.randomUUID().toString(), userId = ownerId, sha256 = sha256Hex(raw),
            kind = RefreshTokenKind.LONG_LIVED, clientName = name, createdAt = now.toString(),
            expiresAt = now.plus(Duration.ofDays(lifespanDays.coerceIn(1, 3650).toLong())).toString(),
            role = role,
        )
        persist(document.copy(refreshTokens = document.refreshTokens + record))
        return raw
    }

    // ------------------------------------------------------------------ verification

    /**
     * The principal a bearer / WebSocket token stands for: a live access token, a long-lived token or a legacy
     * owner token. Null for anything else (revoked, expired, or belonging to a disabled user). Digests are compared in
     * constant time.
     */
    fun authenticate(token: String?): Principal? {
        if (token.isNullOrBlank() || token.length > 512) return null
        synchronized(this) {
            val digest = sha256Hex(token)
            val t = now()
            accessTokens.values.removeIf { it.expiresAt.isBefore(t) }
            accessTokens[digest]?.let { grant -> return principalOf(grant.userId) }
            findToken(token, RefreshTokenKind.LONG_LIVED)?.let { record -> return principalForLongLived(record) }
        }
        if (legacyTokens.verify(token)) return LEGACY_OWNER
        return null
    }

    private fun principalOf(userId: String): Principal? =
        document.users.firstOrNull { it.id == userId && it.active }?.let { Principal(it.id, it.name, it.role, it.username) }

    private fun principalForLongLived(record: RefreshTokenRecord): Principal? {
        if (record.userId == LEGACY_OWNER_ID) return Principal(LEGACY_OWNER_ID, "Owner (token)", record.role ?: Role.OWNER)
        val user = document.users.firstOrNull { it.id == record.userId && it.active } ?: return null
        val role = record.role?.let { Role.weakest(it, user.role) } ?: user.role
        return Principal(user.id, user.name, role, user.username)
    }

    /** Constant-time scan over every stored token of [kind] (all kinds when null); expired long-lived tokens never match. */
    private fun findToken(raw: String, kind: RefreshTokenKind?): RefreshTokenRecord? {
        val digest = sha256Hex(raw).toByteArray(StandardCharsets.US_ASCII)
        var match: RefreshTokenRecord? = null
        for (record in document.refreshTokens) {
            if (kind != null && record.kind != kind) continue
            if (MessageDigest.isEqual(digest, record.sha256.toByteArray(StandardCharsets.US_ASCII))) match = record
        }
        val expiry = match?.expiresAt?.let { runCatching { Instant.parse(it) }.getOrNull() }
        if (expiry != null && expiry.isBefore(now())) return null
        return match
    }

    // ------------------------------------------------------------------ internals

    /** Removes [record] (persisted first) and the access tokens issued from it; returns the digests revoked. */
    private fun revokeRecord(record: RefreshTokenRecord): Set<String> {
        persist(document.copy(refreshTokens = document.refreshTokens.filter { it.id != record.id }))
        val access = accessTokens.filterValues { it.refreshTokenId == record.id }.keys.toSet()
        accessTokens.keys.removeAll(access)
        return access + record.sha256
    }

    private fun issueRefreshAndAccess(user: User, clientId: String?): TokenGrant {
        val raw = newSecret()
        val t = now()
        val record = RefreshTokenRecord(
            id = UUID.randomUUID().toString(), userId = user.id, sha256 = sha256Hex(raw),
            kind = RefreshTokenKind.NORMAL, clientId = clientId?.take(200), createdAt = t.toString(), lastUsedAt = t.toString(),
        )
        // Bound growth: keep the newest 50 normal refresh tokens per user (this one included).
        val dropped = document.refreshTokens.filter { it.userId == user.id && it.kind == RefreshTokenKind.NORMAL }.dropLast(49)
        val droppedIds = dropped.map { it.id }.toSet()
        val droppedAccess = accessTokens.filterValues { it.refreshTokenId in droppedIds }.keys.toSet()
        persist(document.copy(refreshTokens = document.refreshTokens.filter { it.id !in droppedIds } + record))
        accessTokens.keys.removeAll(droppedAccess)
        notifyRevoked(droppedAccess + dropped.map { it.sha256 })
        return TokenGrant(issueAccess(user.id, record.id), accessTokenTtl.seconds, raw)
    }

    private fun issueAccess(userId: String, refreshTokenId: String): String {
        val raw = newSecret()
        accessTokens[sha256Hex(raw)] = AccessGrant(userId, refreshTokenId, now().plus(accessTokenTtl))
        return raw
    }

    private fun newAuthCode(userId: String, clientId: String?): String {
        val code = newSecret()
        val t = now()
        authCodes.values.removeIf { it.expiresAt.isBefore(t) }
        authCodes[sha256Hex(code)] = AuthCode(userId, clientId, t.plus(Duration.ofMinutes(10)))
        return code
    }

    private fun newUser(name: String, username: String, role: Role, hash: String): User {
        val normalized = normalizeUsername(username)
        if (!USERNAME.matches(normalized)) throw AuthException("invalid_format", "Username must be 1-64 characters: a-z, 0-9, . _ -")
        if (document.users.any { it.username == normalized }) throw AuthException("username_exists", "Username already exists")
        val display = name.trim().take(100).ifEmpty { normalized }
        return User(UUID.randomUUID().toString(), normalized, display, role, hash, now().toString())
    }

    private fun validatePassword(password: String): String {
        if (password.length < 8) throw AuthException("invalid_format", "Password must have at least 8 characters")
        if (password.length > 1024) throw AuthException("invalid_format", "Password is too long")
        return password
    }

    private fun notifyRevoked(digests: Set<String>) {
        if (digests.isNotEmpty()) revocationListeners.forEach { it(digests) }
    }

    /** Writes [next] to the store; only then does it become the in-memory document. */
    private fun persist(next: AuthDocument) {
        store.write(KEY, json.encodeToString(AuthDocument.serializer(), next))
        document = next
    }

    private fun load(): AuthDocument {
        val raw = store.read(KEY) ?: return AuthDocument()
        return try {
            json.decodeFromString(AuthDocument.serializer(), raw)
        } catch (e: SerializationException) {
            throw IllegalStateException("Auth file '$KEY.json' in the data directory is corrupt. Fix it or restore it from a backup.", e)
        }
    }

    private fun newSecret(): String {
        val bytes = ByteArray(32).also(random::nextBytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    companion object {
        private const val KEY = "server.auth"
        private val USERNAME = Regex("^[a-z0-9._-]{1,64}$")

        /** Long-lived tokens per user (the legacy owner counts as one user). */
        const val MAX_LONG_LIVED_TOKENS = 50

        const val LEGACY_OWNER_ID = "legacy-owner"
        val LEGACY_OWNER = Principal(LEGACY_OWNER_ID, "Owner (token)", Role.OWNER, legacyOwner = true)

        fun normalizeUsername(username: String): String = username.trim().lowercase()

        fun sha256Hex(raw: String): String = TokenStore.sha256Hex(raw)
    }
}
