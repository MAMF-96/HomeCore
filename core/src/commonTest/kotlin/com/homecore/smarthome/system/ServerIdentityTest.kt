package com.homecore.smarthome.system

import com.homecore.smarthome.integration.camera.toHex
import com.homecore.smarthome.model.BackendType
import com.homecore.smarthome.storage.InMemoryKeyValueStore
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ServerIdentityTest {
    @Test
    fun hmacMatchesRfc4231() {
        // RFC 4231 test case 1 and 2 (and a key longer than the block size: case 6).
        assertEquals("b0344c61d8db38535ca8afceaf0bf12b881dc200c9833da726e9376c2e32cff7", IdentityProof.hmacSha256(ByteArray(20) { 0x0b }, "Hi There".encodeToByteArray()).toHex())
        assertEquals("5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843", IdentityProof.hmacSha256("Jefe".encodeToByteArray(), "what do ya want for nothing?".encodeToByteArray()).toHex())
        assertEquals("60e431591ee0b67f0d8a26aacbf5b77f8e0bc6213728c5140546040f0ee37f54", IdentityProof.hmacSha256(ByteArray(131) { 0xaa.toByte() }, "Test Using Larger Than Block-Size Key - Hash Key First".encodeToByteArray()).toHex())
    }

    private val id = ServerIdentity("a".repeat(32), "b".repeat(32), "c".repeat(64))

    @Test
    fun onlyTheMatchingSecretInstanceAndNonceVerify() {
        val nonce = IdentityProof.newNonce()
        assertNotEquals(nonce, IdentityProof.newNonce())
        val good = IdentityProof.expected(id, nonce)
        assertTrue(IdentityProof.verify(id, nonce, id.instanceId, good))
        assertFalse(IdentityProof.verify(id, nonce, "x".repeat(32), good), "another instance")
        assertFalse(IdentityProof.verify(id, nonce, id.instanceId, IdentityProof.expected(id.copy(secret = "d".repeat(64)), nonce)), "another secret")
        assertFalse(IdentityProof.verify(id, IdentityProof.newNonce(), id.instanceId, good), "a replayed answer to another nonce")
        assertFalse(IdentityProof.verify(id, nonce, id.instanceId, good.dropLast(1)))
        assertFalse(IdentityProof.verify(id, nonce, null, good))
        assertFalse(IdentityProof.verify(id, nonce, id.instanceId, null))
    }

    @Test
    fun storeRoundTripsAndClears() {
        val store = ServerIdentityStore(InMemoryKeyValueStore())
        assertNull(store.load())
        store.save(id)
        assertEquals(id, store.load())
        store.clear()
        assertNull(store.load())
    }

    /** An address that answers `/healthz` (so a plain "is something there" probe passes) but is not the paired server never wins. */
    @Test
    fun managerSwitchesOnlyToAddressesThatProveTheirIdentity() = runTest {
        val real = ServerEndpoint("home.example.com", 443, useTls = true, kind = ServerEndpoint.KIND_EXTERNAL)
        val impostor = ServerEndpoint("evil.example.org", 443, useTls = true, kind = ServerEndpoint.KIND_EXTERNAL)
        val lan = ServerEndpoint("192.168.1.5", 8123)
        val prefs = FakePrefs()
        val store = EndpointStore(InMemoryKeyValueStore()).also { it.save(listOf(impostor, real, lan)) }
        val asked = mutableListOf<String>()
        // What each address answers: the impostor has no key and invents a signature; the real one signs.
        val answers: (ServerEndpoint, String) -> Pair<String?, String?> = { e, nonce ->
            when (e.host) {
                "home.example.com" -> id.instanceId to IdentityProof.expected(id, nonce)
                "evil.example.org" -> id.instanceId to "0".repeat(64)
                else -> null to null
            }
        }
        val mgr = EndpointManager(prefs, store, { e ->
            asked += e.host
            val nonce = IdentityProof.newNonce()
            val (inst, sig) = answers(e, nonce)
            IdentityProof.verify(id, nonce, inst, sig)
        })
        assertEquals(real, mgr.reselect())
        assertEquals(listOf("192.168.1.5", "evil.example.org", "home.example.com"), asked)
        assertEquals("home.example.com", prefs.hubConfig.value.host)
        // Only the impostor is left: nothing is switched to, the current address and the token stay as they are.
        store.save(listOf(impostor, impostor.copy(host = "evil2.example.org")))
        prefs.hubConfig.value = prefs.hubConfig.value.copy(host = "192.168.1.5", httpPort = 8123, useTls = false)
        assertNull(EndpointManager(prefs, store, { e -> val n = IdentityProof.newNonce(); val (i, s) = answers(e, n); IdentityProof.verify(id, n, i, s) }).reselect())
        assertEquals("192.168.1.5", prefs.hubConfig.value.host)
        assertEquals("SECRET-TOKEN", prefs.hubConfig.value.apiToken)
        assertEquals(BackendType.HOMECORE_SERVER, prefs.hubConfig.value.backend)
    }
}
