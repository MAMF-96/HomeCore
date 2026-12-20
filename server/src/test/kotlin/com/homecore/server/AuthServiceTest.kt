package com.homecore.server

import com.homecore.server.auth.AuthException
import com.homecore.server.auth.AuthService
import com.homecore.server.auth.PairingService
import com.homecore.server.auth.Passwords
import com.homecore.server.auth.RateLimiter
import com.homecore.server.auth.Role
import com.homecore.server.auth.Principal
import com.homecore.server.auth.TokenStore
import com.homecore.smarthome.storage.InMemoryKeyValueStore
import java.time.Duration
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AuthServiceTest {
    private var clock = Instant.parse("2026-12-01T10:00:00Z")
    private val store = InMemoryKeyValueStore()
    private val auth = AuthService(store, TokenStore(store), now = { clock })

    @Test
    fun passwordHashesAreSaltedPbkdf2() {
        val a = Passwords.hash("correct horse")
        val b = Passwords.hash("correct horse")
        assertTrue(a.startsWith("pbkdf2-sha256$310000$"), a)
        assertTrue(a != b, "salted")
        assertTrue(Passwords.verify("correct horse", a))
        assertFalse(Passwords.verify("wrong", a))
        assertFalse(Passwords.verify("correct horse", "garbage"))
        assertFailsWith<IllegalArgumentException> { Passwords.hash("x", iterations = 1000) }
    }

    @Test
    fun onboardingOnlyOnceAndNoPlainPasswordsStored() {
        auth.onboard("Alice", "alice", "correct horse", null)
        assertFailsWith<AuthException> { auth.onboard("Eve", "eve", "eve password", null) }
        assertEquals(Role.OWNER, auth.users().single().role)
        assertFalse(store.snapshot().values.any { it.contains("correct horse") })
        // A fresh service on the same store sees the user.
        assertTrue(AuthService(store, TokenStore(store)).hasUsers())
    }

    @Test
    fun accessTokensExpireAfterThirtyMinutes() {
        auth.onboard("Alice", "alice", "correct horse", null)
        val grant = auth.passwordGrant("alice", "correct horse", "app")
        assertNotNull(auth.authenticate(grant.accessToken))
        clock = clock.plus(Duration.ofMinutes(31))
        assertNull(auth.authenticate(grant.accessToken))
        val refreshed = auth.refreshGrant(grant.refreshToken!!, "app")
        assertEquals("alice", auth.authenticate(refreshed.accessToken)?.username)
    }

    @Test
    fun weakPasswordsAndDuplicateUsersAreRejected() {
        assertFailsWith<AuthException> { auth.onboard("A", "alice", "short", null) }
        auth.onboard("Alice", "alice", "correct horse", null)
        assertFailsWith<AuthException> { auth.createUser("Alice 2", "ALICE", "another password", Role.USER) }
        assertFailsWith<AuthException> { auth.createUser("Owner 2", "owner2", "another password", Role.OWNER) }
    }

    @Test
    fun pairingCodesExpireAfterFiveMinutes() {
        auth.onboard("Alice", "alice", "correct horse", null)
        val owner = auth.authenticate(auth.passwordGrant("alice", "correct horse", null).accessToken)!!
        val pairing = PairingService(auth, now = { clock })
        val offer = pairing.start(owner, "192.168.1.2", 8123)
        assertEquals("homecore://pair?host=192.168.1.2&port=8123&code=${offer.code}", offer.payload)
        clock = clock.plus(Duration.ofMinutes(6))
        assertFailsWith<AuthException> { pairing.claim(offer.code, "Phone") }

        val fresh = pairing.start(owner, "192.168.1.2", 8123)
        val token = pairing.claim(fresh.code.replace("-", " "), "Phone")
        assertEquals("alice", auth.authenticate(token)?.username)
        assertFailsWith<AuthException> { pairing.claim(fresh.code, "Phone") }
    }

    @Test
    fun rateLimiterBlocksWithinWindow() {
        var now = 0L
        val limiter = RateLimiter(maxAttempts = 2, windowMillis = 1000, now = { now })
        assertTrue(limiter.tryAcquire("a"))
        assertTrue(limiter.tryAcquire("a"))
        assertFalse(limiter.tryAcquire("a"))
        assertTrue(limiter.tryAcquire("b"))
        now = 1000
        assertTrue(limiter.tryAcquire("a"))
    }

    @Test
    fun refreshTokensExpireAfterNinetyDaysWithoutUse() {
        val refreshAuth = AuthService(store, TokenStore(store), now = { clock })
        refreshAuth.onboard("Alice", "alice", "correct horse", null)
        val grant = refreshAuth.passwordGrant("alice", "correct horse", "app")
        val refresh = grant.refreshToken!!
        clock = clock.plus(Duration.ofDays(89))
        refreshAuth.refreshGrant(refresh, "app") // use resets the idle clock
        clock = clock.plus(Duration.ofDays(89))
        refreshAuth.refreshGrant(refresh, "app")
        clock = clock.plus(Duration.ofDays(91))
        assertFailsWith<AuthException> { refreshAuth.refreshGrant(refresh, "app") }
    }

    @Test
    fun revokingAnAccessTokenKeepsTheRefreshToken() {
        val seen = mutableListOf<Set<String>>()
        auth.addRevocationListener { seen += it }
        auth.onboard("Alice", "alice", "correct horse", null)
        val grant = auth.passwordGrant("alice", "correct horse", "app")
        auth.revoke(grant.accessToken)
        assertNull(auth.authenticate(grant.accessToken))
        assertEquals(listOf(setOf(AuthService.sha256Hex(grant.accessToken))), seen, "listeners learn the revoked digest")
        // The refresh token is still good: a new access token comes from it.
        assertEquals("alice", auth.authenticate(auth.refreshGrant(grant.refreshToken!!, "app").accessToken)?.username)
    }

    @Test
    fun failedSignInsBlockTheNameAfterFiveTriesUntilTheBackoffPasses() {
        auth.onboard("Alice", "alice", "correct horse", null)
        repeat(5) { assertFailsWith<AuthException> { auth.passwordGrant("alice", "wrong password", null) } }
        // Even the right password is refused for a while: the name is blocked.
        assertEquals("too_many_attempts", assertFailsWith<AuthException> { auth.passwordGrant("alice", "correct horse", null) }.code)
        clock = clock.plus(Duration.ofSeconds(31))
        assertNotNull(auth.passwordGrant("alice", "correct horse", null).accessToken)
    }

    @Test
    fun longLivedTokenCapsAndRolesAreEnforced() {
        auth.onboard("Alice", "alice", "correct horse", null)
        val owner = auth.authenticate(auth.passwordGrant("alice", "correct horse", null).accessToken)!!
        // A token may not be more powerful than the principal that creates it.
        val user = auth.createUser("Bob", "bob", "bob password", Role.USER)
        val bob = Principal(user.id, user.name, Role.USER, user.username)
        assertFailsWith<AuthException> { auth.createLongLivedToken(bob, "x", role = Role.ADMIN) }
        val scoped = auth.createLongLivedToken(owner, "scoped", role = Role.USER)
        assertEquals(Role.USER, auth.authenticate(scoped)?.role)
        // The cap applies per user.
        repeat(50) { auth.createLongLivedToken(bob, "t$it") }
        assertEquals("too_many_tokens", assertFailsWith<AuthException> { auth.createLongLivedToken(bob, "one more") }.code)
    }
}
