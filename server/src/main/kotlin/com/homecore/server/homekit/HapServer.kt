package com.homecore.server.homekit

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.math.BigInteger
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import kotlin.concurrent.thread

/** What the HAP server needs from the bridge: keys, pairings, the accessory database and the characteristic I/O. */
interface HapHost {
    val deviceId: String
    val ltsk: ByteArray
    val ltpk: ByteArray
    val setupCode: String
    val setupId: String

    fun pairings(): Map<String, ByteArray>
    fun addPairing(id: String, ltpk: ByteArray, admin: Boolean)
    fun removePairing(id: String)
    /** Forgets every controller (the last admin was removed). */
    fun removeAllPairings() { pairings().keys.toList().forEach(::removePairing) }
    fun isAdmin(id: String): Boolean
    fun isPaired(id: String): Boolean = pairings().containsKey(id)
    fun failedSetupAttempts(): Int
    fun recordFailedSetupAttempt()
    fun resetSetupFailures()

    fun accessories(): JsonObject
    /** Current values of `"aid.iid"` characteristics (the `id` query of `GET /characteristics`). */
    fun readCharacteristics(ids: List<Pair<Int, Int>>): JsonArray
    /** HAP status for subscribing to events of `aid.iid`: 0, -70409 (no such characteristic) or -70406 (no notification support). */
    fun subscriptionStatus(aid: Int, iid: Int): Int = 0
    /** Applies the value writes of a `PUT /characteristics` body; answers one `{aid, iid, status}` per write, in order. */
    suspend fun writeCharacteristics(writes: List<HapWrite>): JsonArray
}

/** One requested write: a value and/or an event subscription change for `aid.iid`. */
class HapWrite(val aid: Int, val iid: Int, val value: JsonElement?, val events: Boolean?)

/**
 * The HomeKit Accessory Protocol over IP (HAP R2): an HTTP-like protocol on its own TCP port with pair-setup (SRP-6a, PIN),
 * pair-verify (X25519, Ed25519) and encrypted sessions. Bounded: at most [MAX_CONNECTIONS] open connections, requests up to
 * [MAX_BODY] bytes, an idle timeout, and pair-setup refused after [MAX_SETUP_FAILURES] failed proofs (HAP section 5.6.3).
 * A connection that has not completed pair-verify within [unverifiedTimeoutMs] is dropped, each address may hold at most
 * [MAX_UNVERIFIED_PER_IP] unverified connections, and when the table is full the oldest unverified one is evicted. Only one
 * connection at a time may run pair-setup (the others get kTLVError_Busy).
 * Secrets never go to a log line: the setup code and keys are only in the bridge's 0600 file.
 */
class HapServer(
    private val host: HapHost,
    private val port: Int,
    private val unverifiedTimeoutMs: Long = UNVERIFIED_TIMEOUT_MS,
) {
    private val log = LoggerFactory.getLogger("homecore.server.homekit")
    private val open = java.util.Collections.synchronizedSet(LinkedHashSet<Connection>())
    private val setupLock = Any()
    private var setupOwner: Connection? = null

    @Volatile private var socket: ServerSocket? = null

    /** The bound port (the requested one, or the one picked when 0 was asked). */
    val boundPort: Int get() = socket?.localPort ?: port

    fun start() {
        val s = ServerSocket()
        s.reuseAddress = true
        s.bind(InetSocketAddress(port))
        socket = s
        thread(isDaemon = true, name = "homekit-accept") {
            while (!s.isClosed) {
                val client = try { s.accept() } catch (e: IOException) { break }
                val connection = Connection(client)
                if (!admit(connection)) {
                    runCatching { client.close() }
                    continue
                }
                thread(isDaemon = true, name = "homekit-conn") {
                    try {
                        connection.serve()
                    } catch (e: Exception) {
                        if (e !is IOException) log.debug("HAP connection ended: {}", e.javaClass.simpleName)
                    } finally {
                        connection.release()
                    }
                }
            }
        }
        log.info("HomeKit bridge listening on port {}", boundPort)
    }

    fun stop() {
        socket?.close()
        socket = null
        closeAll()
    }

    /** Closes every connection (pairings were reset). */
    fun closeAll() {
        synchronized(open) { open.toList() }.forEach { it.close() }
    }

    /** Closes the connections whose controller is no longer paired (a pairing was removed or reset). */
    fun pairingsChanged() = closeUnpaired(except = null)

    private fun closeUnpaired(except: Connection?) {
        val ids = host.pairings().keys
        synchronized(open) { open.toList() }.forEach { c ->
            val id = c.controllerId
            if (c !== except && id != null && id !in ids) c.close()
        }
    }

    /** Adds [c] to the table unless it is full of verified sessions; evicts the oldest unverified connection to make room. */
    private fun admit(c: Connection): Boolean {
        val evicted = ArrayList<Connection>()
        val admitted = synchronized(open) {
            val unverifiedHere = open.filter { !it.verified && it.remote == c.remote }.sortedBy { it.createdAt }
            if (unverifiedHere.size >= MAX_UNVERIFIED_PER_IP) evicted += unverifiedHere.first()
            if (open.size - evicted.size >= MAX_CONNECTIONS) {
                val oldest = open.filter { !it.verified && it !in evicted }.minByOrNull { it.createdAt }
                if (oldest == null) return@synchronized false
                evicted += oldest
            }
            open -= evicted.toSet()
            open += c
            true
        }
        evicted.forEach { it.close() }
        return admitted
    }

    /** Pushes the current values of [keys] (`"aid.iid"`) to every connection subscribed to them. */
    fun notifyChanged(changes: Map<String, JsonElement?>) {
        if (changes.isEmpty()) return
        val updates = JsonArray(changes.mapNotNull { (key, value) ->
            val (aid, iid) = key.split('.').let { it[0].toInt() to it[1].toInt() }
            if (value == null) null else buildJsonObject {
                put("aid", aid); put("iid", iid); put("value", value)
            }
        })
        if (updates.isEmpty()) return
        val body = buildJsonObject { put("characteristics", updates) }.toString().toByteArray()
        synchronized(open) { open.toList() }.forEach { c -> c.sendEvent(changes.keys, body) }
    }

    private fun claimSetup(c: Connection): Boolean = synchronized(setupLock) {
        val owner = setupOwner
        if (owner == null || owner === c || owner !in open) {
            setupOwner = c
            true
        } else {
            false
        }
    }

    private fun releaseSetup(c: Connection) = synchronized(setupLock) { if (setupOwner === c) setupOwner = null }

    private fun ownsSetup(c: Connection): Boolean = synchronized(setupLock) { setupOwner === c }

    /** One accepted socket: plaintext HTTP until pair-verify, encrypted HAP after. */
    private inner class Connection(private val client: Socket) {
        private val out = client.getOutputStream()
        private val input = client.getInputStream()
        val createdAt: Long = System.nanoTime()
        val remote: String = client.inetAddress?.hostAddress.orEmpty()
        @Volatile private var framer: HapFramer? = null
        @Volatile var controllerId: String? = null
            private set
        val verified: Boolean get() = framer != null && controllerId != null
        private val subscriptions: MutableSet<String> = java.util.Collections.synchronizedSet(HashSet())
        @Volatile private var setup: Srp.Session? = null
        @Volatile private var setupKey: ByteArray? = null
        private val setupUsername = "Pair-Setup"
        @Volatile private var verify: Verify? = null

        private inner class Verify(val ephemeralPub: ByteArray, val shared: ByteArray, val controllerPub: ByteArray, val key: ByteArray)

        fun serve() {
            val deadline = createdAt + unverifiedTimeoutMs * 1_000_000L
            val buffer = ByteArrayOutputStream()
            val chunk = ByteArray(4096)
            while (true) {
                if (framer == null) {
                    // Pair-verify has to finish in time, however slowly the peer drips bytes.
                    val remainingMs = (deadline - System.nanoTime()) / 1_000_000L
                    if (remainingMs <= 0) break
                    client.soTimeout = minOf(remainingMs, IDLE_TIMEOUT_MS.toLong()).toInt().coerceAtLeast(1)
                } else {
                    client.soTimeout = IDLE_TIMEOUT_MS
                }
                val n = try { input.read(chunk) } catch (e: SocketTimeoutException) { -1 }
                if (n < 0) break
                val bytes = framer?.feed(chunk.copyOf(n)) ?: chunk.copyOf(n)
                buffer.write(bytes)
                while (true) {
                    val req = parseRequest(buffer) ?: break
                    val sealed = framer != null
                    val response = handle(req)
                    send(response, sealed)
                    if (!sealed && framer != null && buffer.size() > 0) {
                        // Pair-verify M3 just completed, but more plaintext arrived with it. It was received before the session
                        // was encrypted, so it must never run as a request of the verified controller: drop the connection.
                        return
                    }
                    if (framer != null && !stillPaired()) return
                }
                if (buffer.size() > MAX_HEADER + MAX_BODY) break
            }
        }

        fun close() {
            runCatching { client.close() }
        }

        /** Called when the serve thread ends: leaves the table and frees the pair-setup slot. */
        fun release() {
            synchronized(open) { open -= this }
            releaseSetup(this)
            close()
        }

        private fun stillPaired(): Boolean = controllerId?.let { host.isPaired(it) } == true

        /** Writes [response]; sealed only when the session was already encrypted before the request (pair-verify M4 is plaintext). */
        private fun send(response: ByteArray, sealed: Boolean = framer != null) {
            synchronized(this) {
                val f = framer
                out.write(if (sealed && f != null) f.seal(response) else response)
                out.flush()
            }
        }

        fun sendEvent(keys: Set<String>, body: ByteArray) {
            if (framer == null || subscriptions.intersect(keys).isEmpty()) return
            val head = "EVENT/1.0 200 OK\r\nContent-Type: application/hap+json\r\nContent-Length: ${body.size}\r\n\r\n".toByteArray()
            runCatching { send(head + body) }
        }

        private fun handle(req: HapRequest): ByteArray {
            val paired = framer != null
            // The pairing can disappear while the session lives (removed by another controller, or reset by an admin).
            if (paired && !stillPaired()) throw IOException("pairing removed")
            return when {
                !paired && req.method == "POST" && req.path == "/pair-setup" -> pairSetup(req.body)
                !paired && req.method == "POST" && req.path == "/pair-verify" -> pairVerify(req.body)
                !paired -> response(470, "application/hap+json", """{"status":-70401}""".toByteArray()) // connection authorization required
                req.method == "GET" && req.path == "/accessories" -> json(200, host.accessories().toString())
                req.method == "GET" && req.path == "/characteristics" -> {
                    val ids = req.query("id")?.split(',')?.map { parseId(it) ?: return json(400, """{"status":-70410}""") }
                    if (ids == null || ids.size > MAX_WRITES) return json(400, """{"status":-70410}""")
                    json(200, buildJsonObject { put("characteristics", host.readCharacteristics(ids)) }.toString())
                }
                req.method == "PUT" && req.path == "/characteristics" -> writeCharacteristics(req.body)
                req.method == "POST" && req.path == "/pairings" -> pairings(req.body)
                else -> response(404, "application/hap+json", """{"status":-70402}""".toByteArray())
            }
        }

        private fun parseId(s: String): Pair<Int, Int>? {
            val parts = s.split('.')
            if (parts.size != 2) return null
            return (parts[0].toIntOrNull() ?: return null) to (parts[1].toIntOrNull() ?: return null)
        }

        private fun writeCharacteristics(body: ByteArray): ByteArray {
            val invalid = json(400, """{"status":-70410}""")
            val root = runCatching { HapJson.parse(body) }.getOrNull() ?: return invalid
            val list = root["characteristics"] as? JsonArray ?: return invalid
            if (list.size > MAX_WRITES) return invalid
            val writes = list.map { el ->
                val o = el as? JsonObject ?: return invalid
                val aid = (o["aid"] as? JsonPrimitive)?.content?.toIntOrNull() ?: return invalid
                val iid = (o["iid"] as? JsonPrimitive)?.content?.toIntOrNull() ?: return invalid
                HapWrite(aid, iid, o["value"], (o["ev"] as? JsonPrimitive)?.booleanOrNull)
            }
            val results = IntArray(writes.size)
            val toWrite = ArrayList<Int>()
            writes.forEachIndexed { i, w ->
                if (w.events != null) results[i] = applyEvents(w)
                if (results[i] == 0 && w.value != null) toWrite += i
            }
            if (toWrite.isNotEmpty()) {
                val answers = kotlinx.coroutines.runBlocking { host.writeCharacteristics(toWrite.map { writes[it] }) }
                toWrite.forEachIndexed { k, i ->
                    // A missing or unreadable answer is a failure, never a silent success.
                    results[i] = ((answers.getOrNull(k) as? JsonObject)?.get("status") as? JsonPrimitive)?.intOrNull ?: STATUS_COMMUNICATION
                }
            }
            if (results.all { it == 0 }) return response(204, null, ByteArray(0))
            val statuses = JsonArray(writes.mapIndexed { i, w -> buildJsonObject { put("aid", w.aid); put("iid", w.iid); put("status", results[i]) } })
            return json(207, buildJsonObject { put("characteristics", statuses) }.toString())
        }

        /** Subscribes to or unsubscribes from the events of one characteristic; only existing, notifying ones, within a cap. */
        private fun applyEvents(w: HapWrite): Int {
            val key = "${w.aid}.${w.iid}"
            if (w.events != true) {
                subscriptions -= key
                return 0
            }
            val status = host.subscriptionStatus(w.aid, w.iid)
            if (status != 0) return status
            synchronized(subscriptions) {
                if (key !in subscriptions && subscriptions.size >= MAX_SUBSCRIPTIONS) return STATUS_OUT_OF_RESOURCES
                subscriptions += key
            }
            return 0
        }

        private fun pairings(body: ByteArray): ByteArray {
            val tlv = runCatching { Tlv8.decode(body) }.getOrNull() ?: return json(400, """{"status":-70410}""")
            val id = controllerId ?: return json(401, """{"status":-70401}""")
            fun error(code: Int) = tlvResponse(listOf(Tlv8.STATE to byteArrayOf(2), Tlv8.ERROR to byteArrayOf(code.toByte())))
            if (!host.isAdmin(id)) return error(Tlv8.ERR_AUTHENTICATION)
            return when (tlv[Tlv8.METHOD]?.firstOrNull()?.toInt()) {
                3 -> { // add
                    val who = tlv[Tlv8.IDENTIFIER]?.toString(Charsets.UTF_8)?.takeIf { it.isNotEmpty() } ?: return error(Tlv8.ERR_UNKNOWN)
                    val key = tlv[Tlv8.PUBLIC_KEY]?.takeIf { it.size == LTPK_LENGTH } ?: return error(Tlv8.ERR_UNKNOWN)
                    val perm = tlv[PERMISSIONS]?.singleOrNull()?.toInt()?.takeIf { it == 0 || it == 1 } ?: return error(Tlv8.ERR_UNKNOWN)
                    val all = host.pairings()
                    val existing = all[who]
                    if (existing != null) {
                        // The same controller again only updates its permissions; a different key under a known id is refused.
                        if (!existing.contentEquals(key)) return error(Tlv8.ERR_UNKNOWN)
                        val lastAdmin = host.isAdmin(who) && perm == 0 && all.keys.count { host.isAdmin(it) } == 1
                        if (lastAdmin) return error(Tlv8.ERR_UNKNOWN)
                    } else if (all.size >= MAX_PAIRINGS) {
                        return error(Tlv8.ERR_MAX_PEERS)
                    }
                    host.addPairing(who, key, admin = perm == 1)
                    tlvResponse(listOf(Tlv8.STATE to byteArrayOf(2)))
                }
                4 -> { // remove
                    val who = tlv[Tlv8.IDENTIFIER]?.toString(Charsets.UTF_8) ?: return error(Tlv8.ERR_UNKNOWN)
                    host.removePairing(who)
                    // Without an admin nobody could manage pairings again: removing the last admin forgets every controller.
                    if (host.pairings().keys.none { host.isAdmin(it) }) host.removeAllPairings()
                    // Other sessions of removed controllers end now; this one ends right after its answer is sent.
                    closeUnpaired(except = this)
                    tlvResponse(listOf(Tlv8.STATE to byteArrayOf(2)))
                }
                5 -> { // list: every pairing as identifier, key and permissions, separated by a 0xFF item
                    val items = ArrayList<Pair<Int, ByteArray>>()
                    host.pairings().entries.forEachIndexed { i, (who, key) ->
                        if (i > 0) items += 0xFF to ByteArray(0)
                        items += Tlv8.IDENTIFIER to who.toByteArray()
                        items += Tlv8.PUBLIC_KEY to key
                        items += PERMISSIONS to byteArrayOf(if (host.isAdmin(who)) 1 else 0)
                    }
                    tlvResponse(listOf(Tlv8.STATE to byteArrayOf(2)) + items)
                }
                else -> error(Tlv8.ERR_UNKNOWN)
            }
        }

        // ------------------------------------------------------------------ pair-setup (HAP section 5.6)

        /** Ends this connection's pair-setup attempt: forgets its SRP state and frees the bridge-wide slot. */
        private fun abortSetup() {
            setup = null
            setupKey = null
            releaseSetup(this)
        }

        private fun failSetup(state: Int, error: Int): ByteArray {
            abortSetup()
            return setupError(state, error)
        }

        /** The state an attempt may not continue in: already paired, or too many failed proofs. Null when it may go on. */
        private fun setupRefusal(state: Int): ByteArray? = when {
            host.pairings().isNotEmpty() -> failSetup(state, Tlv8.ERR_UNAVAILABLE)
            host.failedSetupAttempts() >= MAX_SETUP_FAILURES -> failSetup(state, Tlv8.ERR_MAX_TRIES)
            else -> null
        }

        private fun pairSetup(body: ByteArray): ByteArray {
            val tlv = runCatching { Tlv8.decode(body) }.getOrNull() ?: return failSetup(2, Tlv8.ERR_UNKNOWN)
            val state = tlv[Tlv8.STATE]?.singleOrNull()?.toInt() ?: return failSetup(2, Tlv8.ERR_UNKNOWN)
            return when (state) {
                1 -> {
                    // kTLVType_Method must be 0 (pair-setup); a stale half-finished attempt of ours is dropped first.
                    abortSetup()
                    if (tlv[Tlv8.METHOD]?.singleOrNull()?.toInt() != 0) return setupError(2, Tlv8.ERR_UNKNOWN)
                    setupRefusal(2)?.let { return it }
                    if (!claimSetup(this)) return setupError(2, Tlv8.ERR_BUSY)
                    val salt = HapCrypto.randomBytes(16)
                    val v = Srp.verifier(salt, setupUsername, host.setupCode.replace("-", ""))
                    val session = Srp.Session(setupUsername, salt, v)
                    setup = session
                    tlvResponse(listOf(
                        Tlv8.STATE to byteArrayOf(2),
                        Tlv8.SALT to salt,
                        Tlv8.PUBLIC_KEY to Srp.pad(session.publicB),
                    ))
                }
                3 -> {
                    val session = setup?.takeIf { ownsSetup(this) } ?: return failSetup(4, Tlv8.ERR_UNKNOWN)
                    setupRefusal(4)?.let { return it }
                    val a = tlv[Tlv8.PUBLIC_KEY] ?: return failSetup(4, Tlv8.ERR_UNKNOWN)
                    val proof = tlv[Tlv8.PROOF] ?: return failSetup(4, Tlv8.ERR_UNKNOWN)
                    // A malformed A (too long, zero, not below N) is a failed attempt like a wrong proof.
                    val outcome = if (a.size > Srp.LENGTH) null else session.verify(BigInteger(1, a), proof)
                    if (outcome == null) {
                        host.recordFailedSetupAttempt()
                        return failSetup(4, Tlv8.ERR_AUTHENTICATION)
                    }
                    setupKey = outcome.key
                    tlvResponse(listOf(Tlv8.STATE to byteArrayOf(4), Tlv8.PROOF to outcome.m2))
                }
                5 -> {
                    val k = setupKey?.takeIf { ownsSetup(this) } ?: return failSetup(6, Tlv8.ERR_UNKNOWN)
                    setupRefusal(6)?.let { return it }
                    val encrypted = tlv[Tlv8.ENCRYPTED_DATA] ?: return failSetup(6, Tlv8.ERR_UNKNOWN)
                    val encKey = HapCrypto.hkdf(k, "Pair-Setup-Encrypt-Salt".toByteArray(), "Pair-Setup-Encrypt-Info".toByteArray())
                    val inner = HapCrypto.open(encKey, HapCrypto.nonce("PS-Msg05"), ByteArray(0), encrypted)
                        ?: run { host.recordFailedSetupAttempt(); return failSetup(6, Tlv8.ERR_AUTHENTICATION) }
                    val innerTlv = runCatching { Tlv8.decode(inner) }.getOrNull() ?: return failSetup(6, Tlv8.ERR_AUTHENTICATION)
                    val who = innerTlv[Tlv8.IDENTIFIER] ?: return failSetup(6, Tlv8.ERR_AUTHENTICATION)
                    val ltpk = innerTlv[Tlv8.PUBLIC_KEY]?.takeIf { it.size == LTPK_LENGTH } ?: return failSetup(6, Tlv8.ERR_AUTHENTICATION)
                    val sig = innerTlv[Tlv8.SIGNATURE] ?: return failSetup(6, Tlv8.ERR_AUTHENTICATION)
                    val signKey = HapCrypto.hkdf(k, "Pair-Setup-Controller-Sign-Salt".toByteArray(), "Pair-Setup-Controller-Sign-Info".toByteArray())
                    if (!HapCrypto.ed25519Verify(ltpk, signKey + who + ltpk, sig)) {
                        host.recordFailedSetupAttempt()
                        return failSetup(6, Tlv8.ERR_AUTHENTICATION)
                    }
                    host.addPairing(who.toString(Charsets.UTF_8), ltpk, admin = true)
                    host.resetSetupFailures()
                    abortSetup()
                    // M6: the accessory signs its own identity with the pairing key and sends it encrypted.
                    val accessorySign = HapCrypto.hkdf(k, "Pair-Setup-Accessory-Sign-Salt".toByteArray(), "Pair-Setup-Accessory-Sign-Info".toByteArray())
                    val deviceId = host.deviceId.toByteArray()
                    val signature = HapCrypto.ed25519Sign(host.ltsk, accessorySign + deviceId + host.ltpk)
                    val payload = Tlv8.encode(listOf(Tlv8.IDENTIFIER to deviceId, Tlv8.PUBLIC_KEY to host.ltpk, Tlv8.SIGNATURE to signature))
                    val sealed = HapCrypto.seal(encKey, HapCrypto.nonce("PS-Msg06"), ByteArray(0), payload)
                    tlvResponse(listOf(Tlv8.STATE to byteArrayOf(6), Tlv8.ENCRYPTED_DATA to sealed))
                }
                else -> failSetup(state + 1, Tlv8.ERR_UNKNOWN)
            }
        }

        private fun setupError(state: Int, error: Int): ByteArray =
            tlvResponse(listOf(Tlv8.STATE to byteArrayOf(state.toByte()), Tlv8.ERROR to byteArrayOf(error.toByte())))

        // ------------------------------------------------------------------ pair-verify (HAP section 5.7)

        private fun pairVerify(body: ByteArray): ByteArray {
            val tlv = runCatching { Tlv8.decode(body) }.getOrNull() ?: return setupError(1, Tlv8.ERR_UNKNOWN)
            val state = tlv[Tlv8.STATE]?.firstOrNull()?.toInt() ?: return setupError(1, Tlv8.ERR_UNKNOWN)
            return when (state) {
                1 -> {
                    val controllerPub = tlv[Tlv8.PUBLIC_KEY] ?: return setupError(2, Tlv8.ERR_UNKNOWN)
                    if (controllerPub.size != 32) return setupError(2, Tlv8.ERR_UNKNOWN)
                    val (ePriv, ePub) = HapCrypto.x25519()
                    val shared = HapCrypto.x25519Shared(ePriv, controllerPub) ?: return setupError(2, Tlv8.ERR_AUTHENTICATION)
                    val key = HapCrypto.hkdf(shared, "Pair-Verify-Encrypt-Salt".toByteArray(), "Pair-Verify-Encrypt-Info".toByteArray())
                    val info = ePub + host.deviceId.toByteArray() + controllerPub
                    val signature = HapCrypto.ed25519Sign(host.ltsk, info)
                    val inner = Tlv8.encode(listOf(Tlv8.IDENTIFIER to host.deviceId.toByteArray(), Tlv8.SIGNATURE to signature))
                    verify = Verify(ePub, shared, controllerPub, key)
                    tlvResponse(listOf(
                        Tlv8.STATE to byteArrayOf(2),
                        Tlv8.PUBLIC_KEY to ePub,
                        Tlv8.ENCRYPTED_DATA to HapCrypto.seal(key, HapCrypto.nonce("PV-Msg02"), ByteArray(0), inner),
                    ))
                }
                3 -> {
                    val v = verify ?: return setupError(4, Tlv8.ERR_UNKNOWN)
                    val encrypted = tlv[Tlv8.ENCRYPTED_DATA] ?: return setupError(4, Tlv8.ERR_AUTHENTICATION)
                    val inner = HapCrypto.open(v.key, HapCrypto.nonce("PV-Msg03"), ByteArray(0), encrypted)
                        ?: return setupError(4, Tlv8.ERR_AUTHENTICATION)
                    val innerTlv = runCatching { Tlv8.decode(inner) }.getOrNull() ?: return setupError(4, Tlv8.ERR_AUTHENTICATION)
                    val who = innerTlv[Tlv8.IDENTIFIER]?.toString(Charsets.UTF_8) ?: return setupError(4, Tlv8.ERR_AUTHENTICATION)
                    val sig = innerTlv[Tlv8.SIGNATURE] ?: return setupError(4, Tlv8.ERR_AUTHENTICATION)
                    val ltpk = host.pairings()[who] ?: return setupError(4, Tlv8.ERR_AUTHENTICATION)
                    if (!HapCrypto.ed25519Verify(ltpk, v.controllerPub + who.toByteArray() + v.ephemeralPub, sig)) {
                        return setupError(4, Tlv8.ERR_AUTHENTICATION)
                    }
                    // HAP section 6.5.2: the accessory encrypts with the Control-Read key (accessory to controller) and
                    // decrypts with the Control-Write key (controller to accessory).
                    val controllerToAccessory = HapCrypto.hkdf(v.shared, "Control-Salt".toByteArray(), "Control-Write-Encryption-Key".toByteArray())
                    val accessoryToController = HapCrypto.hkdf(v.shared, "Control-Salt".toByteArray(), "Control-Read-Encryption-Key".toByteArray())
                    val reply = tlvResponse(listOf(Tlv8.STATE to byteArrayOf(4)))
                    verify = null
                    controllerId = who
                    framer = HapFramer(readKey = controllerToAccessory, writeKey = accessoryToController)
                    reply
                }
                else -> setupError(state + 1, Tlv8.ERR_UNKNOWN)
            }
        }

        // ------------------------------------------------------------------ HTTP-like framing

        private fun parseRequest(buffer: ByteArrayOutputStream): HapRequest? {
            val bytes = buffer.toByteArray()
            val end = indexOf(bytes, HEADER_END)
            if (end < 0) {
                if (bytes.size > MAX_HEADER) throw IOException("HAP header too large")
                return null
            }
            val head = String(bytes, 0, end, Charsets.ISO_8859_1).split("\r\n")
            val parts = head[0].split(' ')
            if (parts.size < 2) throw IOException("bad request line")
            val headers = head.drop(1).mapNotNull { line -> line.indexOf(':').takeIf { it > 0 }?.let { line.substring(0, it).lowercase() to line.substring(it + 1).trim() } }.toMap()
            val length = headers["content-length"]?.toIntOrNull() ?: 0
            if (length < 0 || length > MAX_BODY) throw IOException("HAP body too large")
            val start = end + HEADER_END.size
            if (bytes.size < start + length) return null
            val body = bytes.copyOfRange(start, start + length)
            val rest = bytes.copyOfRange(start + length, bytes.size)
            buffer.reset()
            buffer.write(rest)
            return HapRequest(parts[0], parts[1], body)
        }

        private fun indexOf(haystack: ByteArray, needle: ByteArray): Int {
            outer@ for (i in 0..haystack.size - needle.size) {
                for (j in needle.indices) if (haystack[i + j] != needle[j]) continue@outer
                return i
            }
            return -1
        }
    }

    private fun HapRequest.query(name: String): String? {
        val q = target.substringAfter('?', "")
        return q.split('&').firstOrNull { it.startsWith("$name=") }?.substringAfter('=')
    }

    companion object {
        const val MAX_CONNECTIONS = 8
        const val MAX_UNVERIFIED_PER_IP = 3
        const val UNVERIFIED_TIMEOUT_MS = 10_000L
        const val MAX_PAIRINGS = 16
        const val MAX_SUBSCRIPTIONS = 256
        const val LTPK_LENGTH = 32
        const val STATUS_COMMUNICATION = -70402
        const val STATUS_OUT_OF_RESOURCES = -70407
        const val MAX_SETUP_FAILURES = 100
        const val MAX_BODY = 64 * 1024
        const val MAX_HEADER = 8 * 1024
        const val MAX_WRITES = 64
        const val IDLE_TIMEOUT_MS = 90_000
        private val HEADER_END = "\r\n\r\n".toByteArray()
        private const val PERMISSIONS = 0x0B

        fun response(status: Int, contentType: String?, body: ByteArray): ByteArray {
            val reason = when (status) { 200 -> "OK"; 204 -> "No Content"; 207 -> "Multi-Status"; 400 -> "Bad Request"; 401 -> "Unauthorized"; 404 -> "Not Found"; 470 -> "Connection Authorization Required"; else -> "Error" }
            val head = StringBuilder("HTTP/1.1 $status $reason\r\n")
            if (contentType != null) head.append("Content-Type: $contentType\r\n")
            head.append("Content-Length: ${body.size}\r\n\r\n")
            return head.toString().toByteArray() + body
        }

        fun json(status: Int, body: String): ByteArray = response(status, "application/hap+json", body.toByteArray())

        fun tlvResponse(items: List<Pair<Int, ByteArray>>): ByteArray = response(200, "application/pairing+tlv8", Tlv8.encode(items))

    }
}

/** A parsed HAP request. */
class HapRequest(val method: String, val target: String, val body: ByteArray) {
    val path: String get() = target.substringBefore('?')
}

/** Parses JSON bodies of HAP requests (the server's own parser, strict about nothing else). */
object HapJson {
    fun parse(body: ByteArray): JsonObject = kotlinx.serialization.json.Json.parseToJsonElement(String(body, Charsets.UTF_8)).jsonObject
}
