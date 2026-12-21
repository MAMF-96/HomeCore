package com.homecore.server.homekit

import com.homecore.smarthome.entity.Context
import com.homecore.smarthome.entity.EntityState
import kotlinx.datetime.Instant
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.net.Socket
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

internal const val SETUP_CODE = "111-22-333"
internal const val SETUP_PASSWORD = "11122333"

/** In-memory bridge state for the protocol tests. */
internal class FakeHost : HapHost {
    override val deviceId = "AA:BB:CC:DD:EE:01"
    override val setupId = "ABCD"
    override val setupCode = SETUP_CODE
    override val ltsk: ByteArray
    override val ltpk: ByteArray
    private val pairs = HashMap<String, Pair<ByteArray, Boolean>>()
    @Volatile var failures = 0
    @Volatile var accessoriesCalls = 0

    init {
        val (seed, pub) = HapCrypto.ed25519()
        ltsk = seed
        ltpk = pub
    }

    override fun pairings(): Map<String, ByteArray> = synchronized(pairs) { pairs.mapValues { it.value.first } }
    override fun addPairing(id: String, ltpk: ByteArray, admin: Boolean) { synchronized(pairs) { pairs[id] = ltpk to admin } }
    override fun removePairing(id: String) { synchronized(pairs) { pairs.remove(id) } }
    override fun isAdmin(id: String): Boolean = synchronized(pairs) { pairs[id]?.second == true }
    override fun failedSetupAttempts(): Int = failures
    override fun recordFailedSetupAttempt() { failures++ }
    override fun resetSetupFailures() { failures = 0 }
    override fun accessories(): JsonObject = buildJsonObject {
        accessoriesCalls++
        put("accessories", JsonArray(listOf(buildJsonObject { put("aid", 1) })))
    }
    override fun readCharacteristics(ids: List<Pair<Int, Int>>): JsonArray = JsonArray(emptyList())
    override suspend fun writeCharacteristics(writes: List<HapWrite>): JsonArray = JsonArray(emptyList())
}

/** A HAP controller: plaintext HTTP until pair-verify, then the encrypted frames both sides derive from the shared secret. */
internal class HapClient(port: Int) : AutoCloseable {
    private val socket = Socket("127.0.0.1", port).apply { soTimeout = 5_000 }
    private val input = socket.getInputStream()
    private val output = socket.getOutputStream()
    private var framer: HapFramer? = null

    fun post(path: String, body: ByteArray): Pair<Int, ByteArray> {
        val head = "POST $path HTTP/1.1\r\nHost: test\r\nContent-Type: application/pairing+tlv8\r\nContent-Length: ${body.size}\r\n\r\n"
        output.write(head.toByteArray(Charsets.ISO_8859_1) + body)
        output.flush()
        return readHttp()
    }

    fun sealedGet(path: String): Pair<Int, ByteArray> = sealed("GET", path, ByteArray(0))

    fun sealed(method: String, path: String, body: ByteArray): Pair<Int, ByteArray> {
        val head = "$method $path HTTP/1.1\r\nHost: test\r\nContent-Length: ${body.size}\r\n\r\n".toByteArray(Charsets.ISO_8859_1)
        output.write(framer!!.seal(head + body))
        output.flush()
        return readHttp()
    }

    /** Writes raw bytes as they are (plaintext). */
    fun sendRaw(bytes: ByteArray) {
        output.write(bytes)
        output.flush()
    }

    /** True once the peer has closed the connection (nothing but end-of-stream is left to read). */
    fun closedByPeer(): Boolean = try {
        input.read() < 0
    } catch (e: java.net.SocketTimeoutException) {
        false
    } catch (e: java.io.IOException) {
        true
    }

    /**
     * Switches to encrypted frames, as a HAP controller does (HAP R2 section 6.5.2): it decrypts what the accessory sends with
     * the Control-Read key (accessory to controller) and encrypts what it sends with the Control-Write key (controller to accessory).
     */
    fun enableEncryption(controlRead: ByteArray, controlWrite: ByteArray) {
        framer = HapFramer(readKey = controlRead, writeKey = controlWrite)
    }

    /** Reads one plaintext HTTP answer, whatever the framing state. */
    fun readPlainResponse(): Pair<Int, ByteArray> = readHttp()

    private fun readHttp(): Pair<Int, ByteArray> {
        val acc = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (true) {
            val bytes = acc.toByteArray()
            val text = String(bytes, Charsets.ISO_8859_1)
            val end = text.indexOf("\r\n\r\n")
            if (end >= 0) {
                val length = Regex("Content-Length: (\\d+)").find(text.substring(0, end))?.groupValues?.get(1)?.toInt() ?: 0
                if (bytes.size >= end + 4 + length) {
                    val status = text.substring(0, end).substringAfter(' ').substringBefore(' ').toInt()
                    return status to bytes.copyOfRange(end + 4, end + 4 + length)
                }
            }
            val n = input.read(buf)
            check(n >= 0) { "connection closed before a full response" }
            val chunk = buf.copyOf(n)
            acc.write(framer?.feed(chunk) ?: chunk)
        }
    }

    override fun close() = socket.close()
}

internal fun withServer(host: HapHost = FakeHost(), unverifiedTimeoutMs: Long = HapServer.UNVERIFIED_TIMEOUT_MS, block: (HapServer, Int) -> Unit) {
    val server = HapServer(host, 0, unverifiedTimeoutMs)
    server.start()
    try {
        block(server, server.boundPort)
    } finally {
        server.stop()
    }
}

class HapProtocolTest {
    @Test
    fun tlv8RoundTripsEmptyAndFragmentedValues() {
        val long = ByteArray(600) { (it % 251).toByte() }
        val encoded = Tlv8.encode(listOf(Tlv8.STATE to byteArrayOf(1), Tlv8.SALT to ByteArray(0), Tlv8.PUBLIC_KEY to long))
        val decoded = Tlv8.decode(encoded)
        assertContentEquals(byteArrayOf(1), decoded[Tlv8.STATE])
        assertContentEquals(ByteArray(0), decoded[Tlv8.SALT])
        assertContentEquals(long, decoded[Tlv8.PUBLIC_KEY])
    }

    @Test
    fun tlv8RejectsTruncatedInput() {
        assertFailsWith<Exception> { Tlv8.decode(byteArrayOf(Tlv8.STATE.toByte(), 5, 1)) }
    }

    @Test
    fun srpControllerAndAccessoryAgreeOnTheKey() {
        val salt = HapCrypto.randomBytes(16)
        val v = Srp.verifier(salt, "Pair-Setup", SETUP_PASSWORD)
        val session = Srp.Session("Pair-Setup", salt, v)
        val client = Srp.Client("Pair-Setup", SETUP_PASSWORD)
        val (m1, key) = client.proof(salt, session.publicB)
        val outcome = assertNotNull(session.verify(client.publicA, m1))
        assertContentEquals(key, outcome.key)
        assertContentEquals(HapCrypto.sha512(Srp.minimal(client.publicA), m1, key), outcome.m2)
    }

    @Test
    fun srpRejectsAWrongPassword() {
        val salt = HapCrypto.randomBytes(16)
        val session = Srp.Session("Pair-Setup", salt, Srp.verifier(salt, "Pair-Setup", SETUP_PASSWORD))
        val (m1, _) = Srp.Client("Pair-Setup", "99999999").proof(salt, session.publicB)
        assertNull(session.verify(Srp.Client("Pair-Setup", "99999999").publicA, m1))
    }

    @Test
    fun framerRoundTripsLargeMessagesAndRejectsTampering() {
        val key1 = HapCrypto.randomBytes(32)
        val key2 = HapCrypto.randomBytes(32)
        val sender = HapFramer(readKey = key2, writeKey = key1)
        val receiver = HapFramer(readKey = key1, writeKey = key2)
        val message = ByteArray(3_000) { (it * 7).toByte() }
        val wire = sender.seal(message)
        // Deliver in small pieces: a partial frame waits until it is complete.
        var plain = ByteArray(0)
        for (chunk in wire.toList().chunked(97)) plain += receiver.feed(chunk.toByteArray())
        assertContentEquals(message, plain)

        val tampered = HapFramer(readKey = key1, writeKey = key2)
        val bad = sender.seal(byteArrayOf(1, 2, 3)).also { it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte() }
        assertFailsWith<SecurityException> { tampered.feed(bad) }
    }

    @Test
    fun tlvAndCryptoPrimitivesRoundTrip() {
        val (aPriv, aPub) = HapCrypto.x25519()
        val (bPriv, bPub) = HapCrypto.x25519()
        assertContentEquals(HapCrypto.x25519Shared(aPriv, bPub), HapCrypto.x25519Shared(bPriv, aPub))

        val (seed, pub) = HapCrypto.ed25519()
        val signature = HapCrypto.ed25519Sign(seed, "hello".toByteArray())
        assertTrue(HapCrypto.ed25519Verify(pub, "hello".toByteArray(), signature))
        assertFalse(HapCrypto.ed25519Verify(pub, "hullo".toByteArray(), signature))

        val key = HapCrypto.hkdf(ByteArray(32) { 3 }, "salt".toByteArray(), "info".toByteArray())
        assertEquals(32, key.size)
        assertEquals(64, HapCrypto.hkdf(ByteArray(32) { 3 }, "salt".toByteArray(), "info".toByteArray(), 64).size)
    }

    @Test
    fun setupCodesAndDeviceIdsHaveTheHapShape() {
        repeat(50) {
            assertTrue(Regex("\\d{3}-\\d{2}-\\d{3}").matches(HomeKitBridge.newSetupCode()))
            assertTrue(Regex("[0-9A-Z]{4}").matches(HomeKitBridge.newSetupId()))
            val id = HomeKitBridge.newDeviceId()
            assertTrue(Regex("([0-9A-F]{2}:){5}[0-9A-F]{2}").matches(id))
            assertEquals(0, id.substring(0, 2).toInt(16) and 1, "device id must be unicast")
        }
        assertEquals("Z", HomeKitBridge.base36(35))
        assertEquals("10", HomeKitBridge.base36(36))
    }

    @Test
    fun lightAccessoryMapsOnAndBrightness() {
        val light = EntityState(
            entityId = "light.kitchen",
            state = "on",
            attributes = JsonObject(mapOf("friendly_name" to JsonPrimitive("Kitchen"), "brightness" to JsonPrimitive(255))),
            lastChanged = Instant.fromEpochSeconds(0),
            lastUpdated = Instant.fromEpochSeconds(0),
            context = Context(),
        )
        val entities = object : HapEntities {
            override fun state(entityId: String): EntityState? = light.takeIf { entityId == light.entityId }
            override suspend fun call(domain: String, service: String, data: JsonObject, entityId: String): Result<Unit> = Result.success(Unit)
        }
        val spec = assertNotNull(HapAccessories.spec("light.kitchen", entities))
        assertEquals(HapAccessories.CATEGORY_LIGHTBULB, spec.category)
        assertEquals("Kitchen", spec.name)
        assertEquals(HapAccessories.LIGHTBULB, spec.services.single().type)
        val brightness = spec.services.single().chars.first { it.type == HapAccessories.BRIGHTNESS }
        assertEquals("100", brightness.read?.invoke()?.jsonPrimitive?.content)
    }

    @Test
    fun unpairedRequestsAreRefusedWith470() {
        withServer { _, port ->
            val raw = Socket("127.0.0.1", port).use { s ->
                s.soTimeout = 5_000
                s.getOutputStream().write("GET /accessories HTTP/1.1\r\nHost: test\r\n\r\n".toByteArray())
                s.getOutputStream().flush()
                String(s.getInputStream().readNBytes(32), Charsets.ISO_8859_1)
            }
            assertTrue(raw.startsWith("HTTP/1.1 470"), raw)
        }
    }

    @Test
    fun pairSetupThenPairVerifyThenEncryptedRequests() {
        val host = FakeHost()
        val (ctrlSeed, ctrlPub) = HapCrypto.ed25519()
        withServer(host) { _, port ->
            HapClient(port).use { client ->
                // M1 -> M2: the accessory answers with its salt and public key B.
                val (s2, m2) = client.post("/pair-setup", Tlv8.encode(listOf(Tlv8.STATE to byteArrayOf(1), Tlv8.METHOD to byteArrayOf(0))))
                assertEquals(200, s2)
                val r2 = Tlv8.decode(m2)
                assertEquals(2, r2.getValue(Tlv8.STATE)[0].toInt())

                // M3 -> M4: SRP proof with the setup code.
                val salt = r2.getValue(Tlv8.SALT)
                val b = BigInteger(1, r2.getValue(Tlv8.PUBLIC_KEY))
                val controller = Srp.Client("Pair-Setup", SETUP_PASSWORD)
                val (m1, key) = controller.proof(salt, b)
                val (_, m4) = client.post("/pair-setup", Tlv8.encode(listOf(
                    Tlv8.STATE to byteArrayOf(3),
                    Tlv8.PUBLIC_KEY to Srp.minimal(controller.publicA),
                    Tlv8.PROOF to m1,
                )))
                val r4 = Tlv8.decode(m4)
                assertEquals(4, r4.getValue(Tlv8.STATE)[0].toInt())
                assertContentEquals(HapCrypto.sha512(Srp.minimal(controller.publicA), m1, key), r4.getValue(Tlv8.PROOF))

                // M5 -> M6: the controller sends its identity, signed, encrypted under the session key.
                val encKey = HapCrypto.hkdf(key, "Pair-Setup-Encrypt-Salt".toByteArray(), "Pair-Setup-Encrypt-Info".toByteArray())
                val signKey = HapCrypto.hkdf(key, "Pair-Setup-Controller-Sign-Salt".toByteArray(), "Pair-Setup-Controller-Sign-Info".toByteArray())
                val who = "controller-1".toByteArray()
                val inner = Tlv8.encode(listOf(
                    Tlv8.IDENTIFIER to who,
                    Tlv8.PUBLIC_KEY to ctrlPub,
                    Tlv8.SIGNATURE to HapCrypto.ed25519Sign(ctrlSeed, signKey + who + ctrlPub),
                ))
                val (_, m6) = client.post("/pair-setup", Tlv8.encode(listOf(
                    Tlv8.STATE to byteArrayOf(5),
                    Tlv8.ENCRYPTED_DATA to HapCrypto.seal(encKey, HapCrypto.nonce("PS-Msg05"), ByteArray(0), inner),
                )))
                val r6 = Tlv8.decode(m6)
                assertEquals(6, r6.getValue(Tlv8.STATE)[0].toInt())
                val accessory = Tlv8.decode(assertNotNull(HapCrypto.open(encKey, HapCrypto.nonce("PS-Msg06"), ByteArray(0), r6.getValue(Tlv8.ENCRYPTED_DATA))))
                val accessorySign = HapCrypto.hkdf(key, "Pair-Setup-Accessory-Sign-Salt".toByteArray(), "Pair-Setup-Accessory-Sign-Info".toByteArray())
                assertTrue(HapCrypto.ed25519Verify(host.ltpk, accessorySign + host.deviceId.toByteArray() + host.ltpk, accessory.getValue(Tlv8.SIGNATURE)))
                assertEquals(1, host.pairings().size)
                assertEquals(0, host.failedSetupAttempts())

                // Pair-setup is closed once a controller is paired.
                HapClient(port).use { second ->
                    val (_, again) = second.post("/pair-setup", Tlv8.encode(listOf(Tlv8.STATE to byteArrayOf(1), Tlv8.METHOD to byteArrayOf(0))))
                    assertEquals(Tlv8.ERR_UNAVAILABLE, Tlv8.decode(again).getValue(Tlv8.ERROR)[0].toInt())
                }
            }
        }
        // Pair-verify on a new connection, then encrypted requests.
        withServer(host) { _, port ->
            HapClient(port).use { client ->
                val (cPriv, cPub) = HapCrypto.x25519()
                val (s2, m2) = client.post("/pair-verify", Tlv8.encode(listOf(Tlv8.STATE to byteArrayOf(1), Tlv8.PUBLIC_KEY to cPub)))
                assertEquals(200, s2)
                val r2 = Tlv8.decode(m2)
                val ePub = r2.getValue(Tlv8.PUBLIC_KEY)
                val shared = assertNotNull(HapCrypto.x25519Shared(cPriv, ePub))
                val key = HapCrypto.hkdf(shared, "Pair-Verify-Encrypt-Salt".toByteArray(), "Pair-Verify-Encrypt-Info".toByteArray())
                val inner = Tlv8.decode(assertNotNull(HapCrypto.open(key, HapCrypto.nonce("PV-Msg02"), ByteArray(0), r2.getValue(Tlv8.ENCRYPTED_DATA))))
                assertTrue(HapCrypto.ed25519Verify(host.ltpk, ePub + host.deviceId.toByteArray() + cPub, inner.getValue(Tlv8.SIGNATURE)))

                // The controller proves itself with the identity it paired with.
                val controllerId = "controller-1".toByteArray()
                val proof = Tlv8.encode(listOf(
                    Tlv8.IDENTIFIER to controllerId,
                    Tlv8.SIGNATURE to HapCrypto.ed25519Sign(ctrlSeed, cPub + controllerId + ePub),
                ))
                val (_, m4) = client.post("/pair-verify", Tlv8.encode(listOf(
                    Tlv8.STATE to byteArrayOf(3),
                    Tlv8.ENCRYPTED_DATA to HapCrypto.seal(key, HapCrypto.nonce("PV-Msg03"), ByteArray(0), proof),
                )))
                assertEquals(4, Tlv8.decode(m4).getValue(Tlv8.STATE)[0].toInt())

                val readKey = HapCrypto.hkdf(shared, "Control-Salt".toByteArray(), "Control-Read-Encryption-Key".toByteArray())
                val writeKey = HapCrypto.hkdf(shared, "Control-Salt".toByteArray(), "Control-Write-Encryption-Key".toByteArray())
                client.enableEncryption(controlRead = readKey, controlWrite = writeKey)
                val (status, body) = client.sealedGet("/accessories")
                assertEquals(200, status)
                assertEquals(1, buildAccessoryCount(body))
            }
        }
    }

    @Test
    fun wrongSetupCodeCountsAsAFailedAttempt() {
        val host = FakeHost()
        withServer(host) { _, port ->
            HapClient(port).use { client ->
                val (_, m2) = client.post("/pair-setup", Tlv8.encode(listOf(Tlv8.STATE to byteArrayOf(1), Tlv8.METHOD to byteArrayOf(0))))
                val r2 = Tlv8.decode(m2)
                val wrong = Srp.Client("Pair-Setup", "99999999")
                val (m1, _) = wrong.proof(r2.getValue(Tlv8.SALT), BigInteger(1, r2.getValue(Tlv8.PUBLIC_KEY)))
                val (_, m4) = client.post("/pair-setup", Tlv8.encode(listOf(
                    Tlv8.STATE to byteArrayOf(3),
                    Tlv8.PUBLIC_KEY to Srp.minimal(wrong.publicA),
                    Tlv8.PROOF to m1,
                )))
                val r4 = Tlv8.decode(m4)
                assertEquals(Tlv8.ERR_AUTHENTICATION, r4.getValue(Tlv8.ERROR)[0].toInt())
                assertEquals(1, host.failedSetupAttempts())
            }
        }
    }

    private fun buildAccessoryCount(body: ByteArray): Int =
        (kotlinx.serialization.json.Json.parseToJsonElement(String(body, Charsets.UTF_8)) as JsonObject)
            .getValue("accessories").let { (it as JsonArray).size }
}
