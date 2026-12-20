package com.homecore.server

import com.homecore.server.api.ClientAddress
import com.homecore.server.auth.FailureBackoff
import com.homecore.server.auth.RateLimiter
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Items 2 and 3: trusted proxies, IPv6 /64 keys, bounded limiter memory, sign-in backoff, failure-only global pairing cap. */
class ClientAddressAndLimitsTest {

    // ------------------------------------------------------------------ item 2

    @Test
    fun forwardedForIsBelievedOnlyFromLoopbackOrTrustedProxies() {
        // A direct client cannot set its own address.
        assertEquals("198.51.100.1", ClientAddress.resolve("198.51.100.1", "203.0.113.9", emptySet()))
        // Loopback peers (the local reverse proxy) are believed; the rightmost untrusted hop is the client.
        assertEquals("203.0.113.9", ClientAddress.resolve("127.0.0.1", "203.0.113.9", emptySet()))
        // A listed proxy in the chain is skipped; the first address to its right that is not a proxy wins.
        assertEquals("203.0.113.9", ClientAddress.resolve("10.0.0.2", "198.18.0.7, 203.0.113.9, 10.0.0.5", setOf("10.0.0.2", "10.0.0.5")))
        // A forged leftmost entry is ignored: the rightmost untrusted hop decides.
        assertEquals("203.0.113.9", ClientAddress.resolve("10.0.0.2", "1.2.3.4, 203.0.113.9", setOf("10.0.0.2")))
        // Garbage in the header falls back to the peer.
        assertEquals("10.0.0.2", ClientAddress.resolve("10.0.0.2", "not-an-ip, 203.0.113.9", setOf("10.0.0.2")))
        assertEquals("10.0.0.2", ClientAddress.resolve("10.0.0.2", "", setOf("10.0.0.2")))
    }

    @Test
    fun trustedProxyEntriesMustBeIpAddresses() {
        assertFailsWith<IllegalArgumentException> { ClientAddress.validateTrustedProxies(listOf("proxy.example.com")) }
        assertEquals(setOf("10.0.0.5"), ClientAddress.validateTrustedProxies(listOf("10.0.0.5")))
    }

    // ------------------------------------------------------------------ item 3

    @Test
    fun ipv6AddressesShareOneBudgetPerSlash64() {
        var t = 0L
        val limiter = RateLimiter(maxAttempts = 2, windowMillis = 60_000, now = { t })
        assertTrue(limiter.tryAcquire("2001:db8:1:2::1"))
        assertTrue(limiter.tryAcquire("2001:db8:1:2:ffff::9"))
        assertFalse(limiter.tryAcquire("2001:db8:1:2::42"), "same /64, budget spent")
        assertTrue(limiter.tryAcquire("2001:db8:1:3::1"), "another /64 has its own budget")
        assertEquals(RateLimiter.normalizeKey("2001:db8:1:2::1"), RateLimiter.normalizeKey("2001:db8:1:2:ffff::9"))
    }

    @Test
    fun fullLimiterEvictsTheOldestWindowInsteadOfRefusing() {
        var t = 0L
        val limiter = RateLimiter(maxAttempts = 1, windowMillis = 60_000, maxKeys = 2, now = { t })
        assertTrue(limiter.tryAcquire("a"))
        t = 1
        assertTrue(limiter.tryAcquire("b"))
        t = 2
        assertTrue(limiter.tryAcquire("c"), "a new key is admitted by evicting the oldest window (a)")
        assertTrue(limiter.tryAcquire("a"), "a was evicted, so it starts a fresh window")
        assertFalse(limiter.tryAcquire("c"), "c keeps its own, still spent, window")
    }

    @Test
    fun signInFailuresBackOffExponentiallyPerUsername() {
        var t = 0L
        val backoff = FailureBackoff(threshold = 3, baseMillis = 1_000, maxMillis = 10_000, now = { t })
        repeat(2) { backoff.recordFailure("alice") }
        assertFalse(backoff.isBlocked("alice"), "below the threshold")
        backoff.recordFailure("alice")
        assertTrue(backoff.isBlocked("alice"))
        assertFalse(backoff.isBlocked("bob"), "other names are not affected")
        t = 1_000
        assertFalse(backoff.isBlocked("alice"), "first block is one base period")
        backoff.recordFailure("alice")
        t = 2_500
        assertTrue(backoff.isBlocked("alice"), "the next block doubles")
        t = 3_000
        assertFalse(backoff.isBlocked("alice"))
        repeat(20) { backoff.recordFailure("alice") }
        t += 10_000
        assertFalse(backoff.isBlocked("alice"), "capped at the maximum")
        backoff.reset("alice")
        assertFalse(backoff.isBlocked("alice"))
    }

    @Test
    fun pairingClaimsCountPerAddressAndGloballyOnlyForFailures() = ServerHarness().use { h ->
        testApplication {
            application { homecoreModule(h.ctx) }
            // Successful claims do not use up the global budget: 35 of them (each from its own address) all succeed.
            repeat(35) { i ->
                val start = client.post("/api/pairing/start") { header(HttpHeaders.Authorization, "Bearer ${h.owner}") }
                val code = parseJson(start.bodyAsText()).str("code")!!
                val claim = client.postJson("/api/pairing/claim", buildJsonObject { put("code", code); put("device_name", "d$i") }) {
                    header("X-Forwarded-For", "198.51.100.${i + 1}")
                }
                assertEquals(HttpStatusCode.OK, claim.status, "claim $i: ${claim.bodyAsText()}")
            }
            // Failed claims (wrong codes, each from its own address) are counted globally: 30 pass, the 31st is refused.
            val statuses = (1..31).map { i ->
                client.postJson("/api/pairing/claim", buildJsonObject { put("code", "AAAA-AAA$i"); put("device_name", "x") }) {
                    header("X-Forwarded-For", "203.0.113.${i}")
                }.status
            }
            assertEquals(HttpStatusCode.Forbidden, statuses[29])
            assertEquals(HttpStatusCode.TooManyRequests, statuses.last(), statuses.toString())
        }
    }

    @Test
    fun forwardedForFromLoopbackGivesEachClientItsOwnPairingBudget() = ServerHarness().use { h ->
        testApplication {
            application { homecoreModule(h.ctx) }
            // Five attempts per address per minute: a sixth from the same forwarded address is refused,
            // while another forwarded address still gets through.
            val same = (1..6).map {
                client.postJson("/api/pairing/claim", buildJsonObject { put("code", "AAAA-AAA$it"); put("device_name", "x") }) {
                    header("X-Forwarded-For", "203.0.113.50")
                }.status
            }
            assertEquals(HttpStatusCode.TooManyRequests, same.last())
            val other = client.postJson("/api/pairing/claim", buildJsonObject { put("code", "AAAA-AAAB"); put("device_name", "x") }) {
                header("X-Forwarded-For", "203.0.113.51")
            }
            assertEquals(HttpStatusCode.Forbidden, other.status)
        }
    }
}
