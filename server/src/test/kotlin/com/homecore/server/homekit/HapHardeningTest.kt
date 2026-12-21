package com.homecore.server.homekit

import com.homecore.smarthome.entity.EntityRuntime
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.math.BigInteger
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** A controller identity: Ed25519 long-term key pair and its pairing id. */
private class Controller(val id: String) {
    val seed: ByteArray
    val pub: ByteArray

    init {
        val (s, p) = HapCrypto.ed25519()
        seed = s
        pub = p
    }
}

private fun setupM1() = Tlv8.encode(listOf(Tlv8.STATE to byteArrayOf(1), Tlv8.METHOD to byteArrayOf(0)))

private fun tlvOf(body: ByteArray) = Tlv8.decode(body)

/** Runs pair-setup M1 to M6 on [client] and returns true when the accessory accepted the controller. */
private fun pairSetup(client: HapClient, c: Controller): Boolean {
    val r2 = tlvOf(client.post("/pair-setup", setupM1()).second)
    val controller = Srp.Client("Pair-Setup", SETUP_PASSWORD)
    val (m1, key) = controller.proof(r2.getValue(Tlv8.SALT), BigInteger(1, r2.getValue(Tlv8.PUBLIC_KEY)))
    client.post("/pair-setup", Tlv8.encode(listOf(Tlv8.STATE to byteArrayOf(3), Tlv8.PUBLIC_KEY to Srp.minimal(controller.publicA), Tlv8.PROOF to m1)))
    val encKey = HapCrypto.hkdf(key, "Pair-Setup-Encrypt-Salt".toByteArray(), "Pair-Setup-Encrypt-Info".toByteArray())
    val signKey = HapCrypto.hkdf(key, "Pair-Setup-Controller-Sign-Salt".toByteArray(), "Pair-Setup-Controller-Sign-Info".toByteArray())
    val who = c.id.toByteArray()
    val inner = Tlv8.encode(listOf(
        Tlv8.IDENTIFIER to who, Tlv8.PUBLIC_KEY to c.pub,
        Tlv8.SIGNATURE to HapCrypto.ed25519Sign(c.seed, signKey + who + c.pub),
    ))
    val r6 = tlvOf(client.post("/pair-setup", Tlv8.encode(listOf(
        Tlv8.STATE to byteArrayOf(5), Tlv8.ENCRYPTED_DATA to HapCrypto.seal(encKey, HapCrypto.nonce("PS-Msg05"), ByteArray(0), inner),
    ))).second)
    return r6[Tlv8.ERROR] == null
}

/** The pair-verify M1 message and the state needed to finish it. */
private class VerifyState(val cPriv: ByteArray, val cPub: ByteArray, val ePub: ByteArray, val shared: ByteArray, val key: ByteArray)

private fun verifyM1(client: HapClient): VerifyState {
    val (cPriv, cPub) = HapCrypto.x25519()
    val r2 = tlvOf(client.post("/pair-verify", Tlv8.encode(listOf(Tlv8.STATE to byteArrayOf(1), Tlv8.PUBLIC_KEY to cPub))).second)
    val ePub = r2.getValue(Tlv8.PUBLIC_KEY)
    val shared = assertNotNull(HapCrypto.x25519Shared(cPriv, ePub))
    return VerifyState(cPriv, cPub, ePub, shared, HapCrypto.hkdf(shared, "Pair-Verify-Encrypt-Salt".toByteArray(), "Pair-Verify-Encrypt-Info".toByteArray()))
}

private fun verifyM3Body(v: VerifyState, c: Controller): ByteArray {
    val who = c.id.toByteArray()
    val proof = Tlv8.encode(listOf(Tlv8.IDENTIFIER to who, Tlv8.SIGNATURE to HapCrypto.ed25519Sign(c.seed, v.cPub + who + v.ePub)))
    return Tlv8.encode(listOf(Tlv8.STATE to byteArrayOf(3), Tlv8.ENCRYPTED_DATA to HapCrypto.seal(v.key, HapCrypto.nonce("PV-Msg03"), ByteArray(0), proof)))
}

private fun controlKeys(v: VerifyState): Pair<ByteArray, ByteArray> = Pair(
    HapCrypto.hkdf(v.shared, "Control-Salt".toByteArray(), "Control-Read-Encryption-Key".toByteArray()),
    HapCrypto.hkdf(v.shared, "Control-Salt".toByteArray(), "Control-Write-Encryption-Key".toByteArray()),
)

/** Completes pair-verify and switches [client] to encrypted frames; returns the HTTP status of M4. */
private fun verified(client: HapClient, c: Controller): Int {
    val v = verifyM1(client)
    val (status, m4) = client.post("/pair-verify", verifyM3Body(v, c))
    if (Tlv8.decode(m4)[Tlv8.ERROR] == null) {
        val (read, write) = controlKeys(v)
        client.enableEncryption(controlRead = read, controlWrite = write)
    }
    return status
}

private fun pairedHost(vararg controllers: Controller, admin: Boolean = true): FakeHost = FakeHost().also { h ->
    controllers.forEach { h.addPairing(it.id, it.pub, admin) }
}

private fun pairingAdd(c: Controller, admin: Boolean, key: ByteArray = c.pub) = Tlv8.encode(listOf(
    Tlv8.STATE to byteArrayOf(1), Tlv8.METHOD to byteArrayOf(3), Tlv8.IDENTIFIER to c.id.toByteArray(),
    Tlv8.PUBLIC_KEY to key, 0x0B to byteArrayOf(if (admin) 1 else 0),
))

private fun pairingRemove(id: String) = Tlv8.encode(listOf(Tlv8.STATE to byteArrayOf(1), Tlv8.METHOD to byteArrayOf(4), Tlv8.IDENTIFIER to id.toByteArray()))

private fun errorOf(body: ByteArray): Int? = tlvOf(body)[Tlv8.ERROR]?.firstOrNull()?.toInt()

private fun waitUntil(timeoutMs: Long = 3_000, condition: () -> Boolean): Boolean {
    val end = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < end) {
        if (condition()) return true
        Thread.sleep(20)
    }
    return condition()
}

class HapHardeningTest {
    // ---------------------------------------------------------------- H1

    @Test
    fun plaintextSentWithPairVerifyM3NeverRunsAsAnEncryptedRequest() {
        val ctrl = Controller("ctrl-1")
        val host = pairedHost(ctrl)
        withServer(host) { _, port ->
            HapClient(port).use { client ->
                val v = verifyM1(client)
                val m3 = verifyM3Body(v, ctrl)
                val head = "POST /pair-verify HTTP/1.1\r\nContent-Length: ${m3.size}\r\n\r\n".toByteArray()
                val injected = "GET /accessories HTTP/1.1\r\nHost: test\r\n\r\n".toByteArray()
                client.sendRaw(head + m3 + injected)
                // M4 is answered in plaintext and the connection is dropped; the injected GET is never served.
                assertTrue(client.closedByPeerAfterResponse())
                assertEquals(0, host.accessoriesCalls)
            }
        }
    }

    // ---------------------------------------------------------------- M1

    @Test
    fun sessionKeysFollowTheSpecDirectionsAndSwappedKeysAreRejected() {
        val ctrl = Controller("ctrl-1")
        val host = pairedHost(ctrl)
        withServer(host) { _, port ->
            HapClient(port).use { client ->
                assertEquals(200, verified(client, ctrl))
                assertEquals(200, client.sealedGet("/accessories").first)
            }
            // A controller that encrypts with the Control-Read key (the accessory's own sending key) is not understood.
            HapClient(port).use { client ->
                val v = verifyM1(client)
                client.post("/pair-verify", verifyM3Body(v, ctrl))
                val (read, write) = controlKeys(v)
                client.enableEncryption(controlRead = write, controlWrite = read)
                assertTrue(runCatching { client.sealedGet("/accessories") }.isFailure)
            }
        }
        assertEquals(1, host.accessoriesCalls)
    }

    // ---------------------------------------------------------------- H2

    @Test
    fun removedPairingsEndTheirSessions() {
        val a = Controller("a")
        val b = Controller("b")
        val host = pairedHost(a, b)
        withServer(host) { server, port ->
            HapClient(port).use { ca ->
                HapClient(port).use { cb ->
                    verified(ca, a); verified(cb, b)
                    assertEquals(200, cb.sealedGet("/accessories").first)
                    host.removePairing("b")
                    // Even before anyone calls pairingsChanged, the next request re-checks the pairing.
                    assertTrue(runCatching { cb.sealedGet("/accessories") }.isFailure)
                    assertEquals(200, ca.sealedGet("/accessories").first)

                    host.removePairing("a")
                    server.pairingsChanged()
                    assertTrue(ca.closedByPeer())
                }
            }
        }
    }

    @Test
    fun resetEndsEverySession() {
        val a = Controller("a")
        val host = pairedHost(a)
        withServer(host) { server, port ->
            HapClient(port).use { ca ->
                verified(ca, a)
                server.closeAll()
                assertTrue(ca.closedByPeer())
            }
        }
    }

    // ---------------------------------------------------------------- M3

    @Test
    fun unverifiedConnectionsAreDroppedAfterTheDeadline() {
        withServer(FakeHost(), unverifiedTimeoutMs = 300) { _, port ->
            HapClient(port).use { client ->
                assertTrue(client.closedByPeer(), "an idle unverified connection is closed")
            }
        }
    }

    @Test
    fun eachAddressKeepsAtMostThreeUnverifiedConnectionsAndTheOldestGoes() {
        withServer(FakeHost(), unverifiedTimeoutMs = 60_000) { _, port ->
            val sockets = ArrayList<HapClient>()
            try {
                repeat(3) { sockets += HapClient(port); Thread.sleep(30) }
                sockets += HapClient(port)
                assertTrue(sockets[0].closedByPeer(), "the oldest unverified connection is evicted")
                assertFalse(sockets[3].closedByPeer())
                assertFalse(sockets[1].closedByPeer())
            } finally {
                sockets.forEach { it.close() }
            }
        }
    }

    // ---------------------------------------------------------------- M4 / L2

    @Test
    fun onlyOneConnectionRunsPairSetupAtATime() {
        withServer(FakeHost()) { _, port ->
            val first = HapClient(port)
            val second = HapClient(port)
            try {
                assertEquals(null, errorOf(first.post("/pair-setup", setupM1()).second))
                assertEquals(Tlv8.ERR_BUSY, errorOf(second.post("/pair-setup", setupM1()).second))
                first.close()
                // The slot is released when the owner disconnects.
                assertTrue(waitUntil { errorOf(second.post("/pair-setup", setupM1()).second) == null })
            } finally {
                first.close(); second.close()
            }
        }
    }

    @Test
    fun pairSetupChecksTheMethodAndRechecksStateAtM3() {
        val host = FakeHost()
        withServer(host) { _, port ->
            HapClient(port).use { c ->
                val noMethod = c.post("/pair-setup", Tlv8.encode(listOf(Tlv8.STATE to byteArrayOf(1)))).second
                assertEquals(Tlv8.ERR_UNKNOWN, errorOf(noMethod))
                val wrong = c.post("/pair-setup", Tlv8.encode(listOf(Tlv8.STATE to byteArrayOf(1), Tlv8.METHOD to byteArrayOf(1)))).second
                assertEquals(Tlv8.ERR_UNKNOWN, errorOf(wrong))
            }
            // Paired between M1 and M3: the attempt is refused.
            HapClient(port).use { c ->
                val r2 = tlvOf(c.post("/pair-setup", setupM1()).second)
                host.addPairing("someone", ByteArray(32) { 1 }, true)
                val ctl = Srp.Client("Pair-Setup", SETUP_PASSWORD)
                val (m1, _) = ctl.proof(r2.getValue(Tlv8.SALT), BigInteger(1, r2.getValue(Tlv8.PUBLIC_KEY)))
                val r4 = c.post("/pair-setup", Tlv8.encode(listOf(Tlv8.STATE to byteArrayOf(3), Tlv8.PUBLIC_KEY to Srp.minimal(ctl.publicA), Tlv8.PROOF to m1))).second
                assertEquals(Tlv8.ERR_UNAVAILABLE, errorOf(r4))
            }
        }
        // Locked out between M1 and M3.
        val locked = FakeHost()
        withServer(locked) { _, port ->
            HapClient(port).use { c ->
                val r2 = tlvOf(c.post("/pair-setup", setupM1()).second)
                locked.failures = HapServer.MAX_SETUP_FAILURES
                val ctl = Srp.Client("Pair-Setup", SETUP_PASSWORD)
                val (m1, _) = ctl.proof(r2.getValue(Tlv8.SALT), BigInteger(1, r2.getValue(Tlv8.PUBLIC_KEY)))
                val r4 = c.post("/pair-setup", Tlv8.encode(listOf(Tlv8.STATE to byteArrayOf(3), Tlv8.PUBLIC_KEY to Srp.minimal(ctl.publicA), Tlv8.PROOF to m1))).second
                assertEquals(Tlv8.ERR_MAX_TRIES, errorOf(r4))
            }
        }
    }

    @Test
    fun invalidSrpPublicValuesAreFailedAttempts() {
        val host = FakeHost()
        withServer(host) { _, port ->
            for (a in listOf(ByteArray(0), ByteArray(Srp.LENGTH + 1) { 1 }, Srp.minimal(Srp.N), Srp.minimal(Srp.N.add(BigInteger.TEN)))) {
                HapClient(port).use { c ->
                    c.post("/pair-setup", setupM1())
                    val r4 = c.post("/pair-setup", Tlv8.encode(listOf(Tlv8.STATE to byteArrayOf(3), Tlv8.PUBLIC_KEY to a, Tlv8.PROOF to ByteArray(64)))).second
                    assertEquals(Tlv8.ERR_AUTHENTICATION, errorOf(r4))
                }
            }
            assertEquals(4, host.failedSetupAttempts())
        }
    }

    // ---------------------------------------------------------------- M5

    @Test
    fun removingTheLastAdminForgetsEveryoneAndEndsSessions() {
        val admin = Controller("admin")
        val guest = Controller("guest")
        val host = FakeHost().also { it.addPairing("admin", admin.pub, true); it.addPairing("guest", guest.pub, false) }
        withServer(host) { _, port ->
            HapClient(port).use { ca ->
                HapClient(port).use { cg ->
                    verified(ca, admin); verified(cg, guest)
                    assertEquals(200, ca.sealed("POST", "/pairings", pairingRemove("admin")).first)
                    assertTrue(host.pairings().isEmpty(), "no admin is left, so the guest is forgotten too")
                    assertTrue(cg.closedByPeer())
                    assertTrue(ca.closedByPeer())
                }
            }
        }
    }

    @Test
    fun addPairingValidatesKeysIdentityAndLimit() {
        val admin = Controller("admin")
        val host = pairedHost(admin)
        withServer(host) { _, port ->
            HapClient(port).use { c ->
                verified(c, admin)
                val other = Controller("other")
                assertEquals(null, errorOf(c.sealed("POST", "/pairings", pairingAdd(other, admin = false)).second))
                assertFalse(host.isAdmin("other"))
                // Same id, same key: permissions are updated.
                assertEquals(null, errorOf(c.sealed("POST", "/pairings", pairingAdd(other, admin = true)).second))
                assertTrue(host.isAdmin("other"))
                // Same id, other key: refused, the stored key stays.
                assertEquals(Tlv8.ERR_UNKNOWN, errorOf(c.sealed("POST", "/pairings", pairingAdd(other, admin = true, key = Controller("x").pub)).second))
                assertContentEquals(other.pub, host.pairings().getValue("other"))
                // A key that is not 32 bytes.
                assertEquals(Tlv8.ERR_UNKNOWN, errorOf(c.sealed("POST", "/pairings", pairingAdd(Controller("short"), false, key = ByteArray(31))).second))
                // At most 16 pairings.
                var added = host.pairings().size
                while (added < HapServer.MAX_PAIRINGS) {
                    assertEquals(null, errorOf(c.sealed("POST", "/pairings", pairingAdd(Controller("c$added"), false)).second))
                    added++
                }
                assertEquals(Tlv8.ERR_MAX_PEERS, errorOf(c.sealed("POST", "/pairings", pairingAdd(Controller("overflow"), false)).second))
                assertEquals(HapServer.MAX_PAIRINGS, host.pairings().size)
            }
        }
    }

    // ---------------------------------------------------------------- L1

    @Test
    fun subscriptionsAreValidatedAndCapped() {
        val ctrl = Controller("ctrl-1")
        val host = object : HapHost by pairedHost(ctrl) {
            override fun subscriptionStatus(aid: Int, iid: Int): Int = if (iid > 1000) -70409 else 0
        }
        withServer(host) { _, port ->
            HapClient(port).use { c ->
                verified(c, ctrl)
                fun subscribe(range: IntRange): Pair<Int, ByteArray> {
                    val list = range.joinToString(",") { """{"aid":1,"iid":$it,"ev":true}""" }
                    return c.sealed("PUT", "/characteristics", """{"characteristics":[$list]}""".toByteArray())
                }
                assertEquals(204, subscribe(1..10).first)
                val (status, body) = subscribe(2000..2000)
                assertEquals(207, status)
                assertTrue(String(body).contains("-70409"))
                // 10 + 3 x 64 distinct subscriptions fit within the cap of 256; 64 more do not all fit.
                for (i in 0 until 3) assertEquals(204, subscribe((100 + i * 64)..(163 + i * 64)).first)
                val (over, overBody) = subscribe(700..763)
                assertEquals(207, over)
                assertTrue(String(overBody).contains("-70407"))
            }
        }
    }

    @Test
    fun configNumberWrapsToOne() {
        assertEquals(2, HomeKitBridge.bumped(1))
        assertEquals(1, HomeKitBridge.bumped(65535))
        assertEquals(1, HomeKitBridge.bumped(0))
    }
}

/** Reads the plaintext answer of a request and reports whether the connection is closed right after it. */
private fun HapClient.closedByPeerAfterResponse(): Boolean {
    // The answer (pair-verify M4) arrives first; after it nothing but end-of-stream may come.
    val answer = readPlainResponse()
    return answer.first == 200 && closedByPeer()
}

private fun bridgeFiles() = Files.createTempDirectory("homecore-homekit")

private fun freePort(): Int = ServerSocket(0).use { it.localPort }

class HomeKitBridgeHardeningTest {
    private fun runtime(): EntityRuntime = EntityRuntime().also { rt ->
        rt.states.set("lock.front", "locked", buildJsonObject { put("friendly_name", "Front") })
        rt.states.set("light.hall", "on", buildJsonObject { put("friendly_name", "Hall"); put("brightness", 128) })
        rt.states.set("climate.hall", "heat", buildJsonObject { put("friendly_name", "Thermostat"); put("temperature", 21.0) })
    }

    private fun charIid(accessories: JsonObject, aid: Int, type: String): Int =
        accessories.getValue("accessories").jsonArray.map { it.jsonObject }.first { it.getValue("aid").jsonPrimitive.content == aid.toString() }
            .getValue("services").jsonArray.flatMap { it.jsonObject.getValue("characteristics").jsonArray }
            .map { it.jsonObject }.first { it.getValue("type").jsonPrimitive.content == type }.getValue("iid").jsonPrimitive.content.toInt()

    private fun statusOf(r: JsonArray) = r.single().jsonObject.getValue("status").jsonPrimitive.content.toInt()

    @Test
    fun characteristicWritesAreValidatedAgainstFormatAndLimits() = runBlocking {
        val dir = bridgeFiles()
        val calls = ArrayList<String>()
        val rt = runtime()
        rt.services.register("lock", "lock") { calls += "lock" }
        rt.services.register("lock", "unlock") { calls += "unlock" }
        rt.services.register("light", "turn_on") { calls += "light.turn_on" }
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob())
        val bridge = HomeKitBridge(dir.resolve("homekit.json"), rt, scope, mdnsEnabled = false)
        try {
            bridge.configure(true, null, freePort(), listOf("lock.front", "light.hall"))
            val acc = bridge.accessories()
            val lockTarget = charIid(acc, 2, HapAccessories.LOCK_TARGET)
            val brightness = charIid(acc, 3, HapAccessories.BRIGHTNESS)

            fun write(aid: Int, iid: Int, v: JsonElement) = statusOf(runBlocking { bridge.writeCharacteristics(listOf(HapWrite(aid, iid, v, null))) })

            for (bad in listOf(JsonPrimitive(2), JsonPrimitive(-1), JsonPrimitive(0.5), JsonPrimitive("1"), JsonPrimitive(true), kotlinx.serialization.json.JsonNull)) {
                assertEquals(-70410, write(2, lockTarget, bad), "lock target $bad")
            }
            assertEquals(emptyList(), calls, "an invalid value never reaches the lock")
            assertEquals(0, write(2, lockTarget, JsonPrimitive(0)))
            assertEquals(listOf("unlock"), calls)
            assertEquals(0, write(2, lockTarget, JsonPrimitive(1)))

            assertEquals(-70410, write(3, brightness, JsonPrimitive(101)))
            assertEquals(-70410, write(3, brightness, JsonPrimitive(-1)))
            assertEquals(-70410, write(3, brightness, JsonPrimitive("50")))
            assertEquals(0, write(3, brightness, JsonPrimitive(50)))
            assertEquals(-70409, write(9, 9, JsonPrimitive(1)), "unknown characteristic")
            assertEquals(-70404, write(2, charIid(acc, 2, HapAccessories.LOCK_CURRENT), JsonPrimitive(1)), "read-only")
            assertEquals(-70409, bridge.subscriptionStatus(9, 9))
            assertEquals(-70406, bridge.subscriptionStatus(1, charIid(acc, 1, "20")))
            assertEquals(0, bridge.subscriptionStatus(2, lockTarget))
        } finally {
            bridge.stop()
            scope.cancel()
        }
    }

    @Test
    fun aCorruptStateFileDisablesTheBridgeAndIsPreserved() = runBlocking {
        val dir = bridgeFiles()
        val file = dir.resolve("homekit.json")
        Files.writeString(file, "{ this is not json")
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob())
        val bridge = HomeKitBridge(file, runtime(), scope, mdnsEnabled = false)
        try {
            assertTrue(Files.exists(dir.resolve("homekit.json.corrupt")))
            assertEquals("{ this is not json", Files.readString(dir.resolve("homekit.json.corrupt")))
            val status = bridge.status()
            assertEquals("false", status.getValue("running").jsonPrimitive.content)
            assertTrue(status.containsKey("error"))
            bridge.startIfEnabled()
            assertFalse(bridge.status().getValue("running").jsonPrimitive.content.toBoolean())
            val failed = runCatching { bridge.configure(true, null, freePort(), null) }
            assertTrue(failed.isFailure)
            assertEquals("{ this is not json", Files.readString(file), "the damaged file is never overwritten")
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun aFailedStartDoesNotPersistEnabled() = runBlocking {
        val dir = bridgeFiles()
        val file = dir.resolve("homekit.json")
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob())
        val bridge = HomeKitBridge(file, runtime(), scope, mdnsEnabled = false)
        ServerSocket(0).use { taken ->
            val failed = runCatching { bridge.configure(true, null, taken.localPort, null) }
            assertTrue(failed.isFailure)
            assertFalse(Files.readString(file).contains("\"enabled\":true"))
            assertEquals("false", bridge.status().getValue("enabled").jsonPrimitive.content)
        }
        scope.cancel()
    }

    @Test
    fun secretFilesAreWrittenAtomicallyWithOwnerOnlyPermissions() {
        val dir = bridgeFiles()
        val file = dir.resolve("secret.json")
        com.homecore.server.storage.writeSecretFile(file, "one")
        com.homecore.server.storage.writeSecretFile(file, "two")
        assertEquals("two\n", Files.readString(file))
        assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(file))
        assertEquals(listOf("secret.json"), Files.list(dir).use { s -> s.map { it.fileName.toString() }.toList() }, "no temp file is left behind")
    }
}
