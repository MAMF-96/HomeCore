package com.homecore.server

import com.homecore.server.auth.AuthService
import com.homecore.server.auth.Principal
import com.homecore.server.auth.Role
import com.homecore.server.auth.ServerIdentity
import com.homecore.server.auth.TokenStore
import com.homecore.server.backup.BackupCrypto
import com.homecore.server.backup.BackupException
import com.homecore.server.backup.BackupService
import com.homecore.server.notify.MobileService
import com.homecore.server.recorder.Recorder
import com.homecore.server.recorder.Statistics
import com.homecore.server.recorder.StatisticsTooLargeException
import com.homecore.smarthome.automation.HomeLocation
import com.homecore.smarthome.entity.Context
import com.homecore.smarthome.entity.EntityRuntime
import com.homecore.smarthome.entity.Event
import com.homecore.smarthome.entity.ServiceTarget
import com.homecore.smarthome.entity.TimeSource
import com.homecore.smarthome.notify.NotificationCenter
import com.homecore.smarthome.notify.NotifyException
import com.homecore.smarthome.presence.PresenceSystem
import com.homecore.smarthome.storage.InMemoryKeyValueStore
import com.homecore.smarthome.storage.KeyValueStore
import com.homecore.smarthome.system.IdentityProof
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.Instant
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CopyOnWriteArrayList
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** H1: the server's identity answers match the app's (shared code path is the spec: HMAC-SHA256 over `homecore-identity-v1|instance|nonce`). */
class ServerIdentityTest {
    @Test
    fun serverAndAppComputeTheSameProofAndNothingElseVerifies() {
        val server = ServerIdentity.ephemeral()
        val keyId = server.newKeyId()
        val app = com.homecore.smarthome.system.ServerIdentity(server.instanceId, keyId, server.secretFor(keyId))
        val nonce = IdentityProof.newNonce()
        assertTrue(ServerIdentity.NONCE.matches(nonce) && ServerIdentity.KEY_ID.matches(keyId))
        assertEquals(IdentityProof.expected(app, nonce), server.respond(keyId, nonce))
        assertTrue(IdentityProof.verify(app, nonce, server.instanceId, server.respond(keyId, nonce)))
        // Another server (other master key, other instance id) cannot answer, even for the same key id and nonce.
        val impostor = ServerIdentity.ephemeral()
        assertFalse(IdentityProof.verify(app, nonce, impostor.instanceId, impostor.respond(keyId, nonce)))
        assertFalse(IdentityProof.verify(app, nonce, server.instanceId, impostor.respond(keyId, nonce)))
        // Another installation's key id has another secret.
        assertNotEquals(server.secretFor(keyId), server.secretFor(server.newKeyId()))
    }

    @Test
    fun identityFileIsCreatedPrivateAndStable() {
        val dir = Files.createTempDirectory("identity")
        try {
            val file = dir.resolve("identity.key")
            val first = ServerIdentity.load(file)
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)))
            val again = ServerIdentity.load(file)
            assertEquals(first.instanceId, again.instanceId)
            assertEquals(first.secretFor("k"), again.secretFor("k"))
            // A damaged file is replaced, not trusted.
            Files.writeString(file, "garbage")
            assertNotEquals(first.instanceId, ServerIdentity.load(file).instanceId)
        } finally { dir.toFile().deleteRecursively() }
    }
}

/** M2: statistics requests are bounded and need no long look-back; short-term rows are purged with the states. */
class StatisticsLimitsTest {
    private val t0 = Instant.parse("2026-12-01T10:00:00Z")
    private var clock = t0
    private val runtime = EntityRuntime(time = TimeSource { clock })
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val dir = Files.createTempDirectory("stats-limits")
    private val recorder = Recorder(dir.resolve("homecore.db"), commitInterval = 20.milliseconds, now = { clock }).also { it.start(scope, runtime.bus.events) }

    @AfterEach
    fun tearDown() { recorder.close(); scope.cancel(); dir.toFile().deleteRecursively() }

    private fun meter(at: Instant, v: String) {
        clock = at
        runtime.states.set("sensor.energy", v, buildJsonObject { put("state_class", "total_increasing"); put("unit_of_measurement", "kWh") })
    }

    @Test
    fun fiveMinuteSpanAndRowCountAreCapped() = runBlocking<Unit> {
        val stats = Statistics(recorder, now = { clock }, maxRows = 3)
        meter(t0, "1"); recorder.flush()
        for (i in 0 until 6) stats.compileSlot(t0.toEpochMilliseconds() + i * Statistics.SLOT_MS)
        assertFailsWith<StatisticsTooLargeException> { stats.during(t0, t0 + 11.hours * 24, listOf("sensor.energy"), "5minute") }
        assertFailsWith<StatisticsTooLargeException> { stats.during(t0, t0 + 30.minutes, listOf("sensor.energy"), "5minute") }
        assertEquals(3, stats.during(t0, t0 + 15.minutes, listOf("sensor.energy"), "5minute").getValue("sensor.energy").size)
    }

    @Test
    fun theFirstPeriodGetsItsChangeFromTheLastRowBeforeTheWindow() = runBlocking<Unit> {
        val stats = Statistics(recorder, now = { clock })
        meter(t0, "100"); meter(t0 + 10.minutes, "105"); meter(t0 + 70.minutes, "112")
        recorder.flush()
        val s0 = t0.toEpochMilliseconds()
        stats.compileSlot(s0); stats.compileSlot(s0 + 2 * Statistics.SLOT_MS); stats.compileHour(s0)
        stats.compileSlot(s0 + 14 * Statistics.SLOT_MS); stats.compileHour(s0 + Statistics.HOUR_MS)
        val rows = stats.during(t0 + 1.hours, t0 + 2.hours, listOf("sensor.energy"), "hour").getValue("sensor.energy")
        assertEquals(1, rows.size)
        assertEquals(7.0, rows.single().change!!, 1e-9)
    }

    @Test
    fun shortTermRowsArePurgedWithTheStatesButHourlyRowsStay() = runBlocking<Unit> {
        val stats = Statistics(recorder, now = { clock })
        meter(t0, "1"); recorder.flush()
        stats.compileSlot(t0.toEpochMilliseconds()); stats.compileHour(t0.toEpochMilliseconds())
        fun count(table: String) = runBlocking { recorder.read { c -> c.createStatement().use { st -> st.executeQuery("SELECT COUNT(*) FROM $table").use { it.next(); it.getInt(1) } } } }
        assertEquals(1, count("statistics_short_term"))
        recorder.purge(t0 + 1.hours)
        assertEquals(0, count("statistics_short_term"))
        assertEquals(1, count("statistics"))
    }
}

/** M3, M4, M6, L2, L6, L9 on the backup service. */
@OptIn(ExperimentalCoroutinesApi::class)
class BackupHardeningTest {
    private lateinit var dir: Path
    private var now = Instant.parse("2026-12-21T10:00:00Z")

    @BeforeEach
    fun setUp() {
        dir = Files.createTempDirectory("homecore-backup-hardening")
        Files.writeString(dir.resolve("core.area_registry.json"), """{"version":1}""")
        Files.createDirectories(dir.resolve("helpers/deep"))
        Files.writeString(dir.resolve("helpers/deep/x.json"), "{}")
        Files.writeString(dir.resolve(".hidden-working-file"), "x")
        Files.writeString(dir.resolve("identity.key"), "id\nkey")
    }

    @AfterEach
    fun tearDown() { BackupService.deleteTree(dir) }

    private fun service(store: InMemoryKeyValueStore? = null, onResult: (String?) -> Unit = {}) =
        BackupService(dir, "0.1.0", clock = { now }, databaseFile = null, store = store, pbkdf2Iterations = 2_000, onScheduleResult = onResult)

    @Test
    fun stagedRestoreIsPrivateAndDotfilesAndIdentityAreNotBackedUp() = runBlocking<Unit> {
        val svc = service()
        val info = svc.create("manual", null)
        val names = java.util.zip.ZipInputStream(Files.newInputStream(dir.resolve("backups").resolve(info.slug))).use { z -> generateSequence { z.nextEntry }.map { it.name }.toList() }
        assertFalse(names.any { it.contains(".hidden") || it.contains("identity.key") }, names.toString())
        // The backup restores (a top-level dot file used to make it unrestorable).
        svc.stageRestore(info.slug, null)
        val staging = dir.resolve(BackupService.STAGING)
        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(staging)))
        Files.walk(staging).use { s ->
            s.forEach { p ->
                if (p == staging) return@forEach
                val want = if (Files.isDirectory(p)) "rwx------" else "rw-------"
                assertEquals(want, PosixFilePermissions.toString(Files.getPosixFilePermissions(p)), p.toString())
            }
        }
        assertTrue(BackupService.applyPendingRestore(dir, now))
        assertEquals("id\nkey", Files.readString(dir.resolve("identity.key")), "the server's identity survives a restore")
    }

    private fun writeZip(slug: String, build: (ZipOutputStream) -> Unit) {
        Files.createDirectories(dir.resolve("backups"))
        Files.newOutputStream(dir.resolve("backups").resolve(slug)).use { out -> ZipOutputStream(out).use(build) }
    }

    @Test
    fun aManifestThatListsAPathTwiceIsCorrupt() = runBlocking<Unit> {
        val slug = "homecore-20261221-100000-manual.hcbackup"
        val sha = java.security.MessageDigest.getInstance("SHA-256").digest("{}".toByteArray()).joinToString("") { "%02x".format(it) }
        writeZip(slug) { z ->
            z.putNextEntry(ZipEntry("data/a.json")); z.write("{}".toByteArray()); z.closeEntry()
            val entry = """{"path":"a.json","size":2,"sha256":"$sha"}"""
            z.putNextEntry(ZipEntry("manifest.json"))
            z.write("""{"format":1,"app":"homecore","version":"0.1.0","created_at":"x","kind":"manual","files":[$entry,$entry]}""".toByteArray()); z.closeEntry()
        }
        assertEquals("corrupt", assertFailsWith<BackupException> { service().stageRestore(slug, null) }.code)
        assertFalse(Files.exists(dir.resolve(BackupService.STAGING)))
    }

    @Test
    fun newBackupsUseSixHundredThousandRoundsAndOlderOnesStillOpen() {
        assertEquals(600_000, BackupCrypto.DEFAULT_ITERATIONS)
        fun roundTrip(iterations: Int): Int {
            val out = java.io.ByteArrayOutputStream()
            BackupCrypto.encrypt(out, "correct horse".toCharArray(), iterations).use { it.write("hello".toByteArray()) }
            val bytes = out.toByteArray()
            val stored = java.nio.ByteBuffer.wrap(bytes, 8, 4).int
            assertEquals("hello", String(BackupCrypto.decrypt(java.io.ByteArrayInputStream(bytes), "correct horse".toCharArray()).readAllBytes()))
            return stored
        }
        assertEquals(600_000, roundTrip(BackupCrypto.DEFAULT_ITERATIONS))
        assertEquals(210_000, roundTrip(210_000), "the iteration count lives in the header, so a backup made before still opens")
    }

    private fun scheduled(svc: BackupService, scope: kotlinx.coroutines.test.TestScope, until: () -> Boolean) {
        svc.start(scope.backgroundScope)
        val limit = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < limit && !until()) { Thread.sleep(20); scope.testScheduler.runCurrent(); scope.testScheduler.advanceTimeBy(1.seconds) }
    }

    @Test
    fun scheduledEncryptedBackupWithoutAReadablePasswordFailsInsteadOfWritingPlaintext() = runTest {
        val results = CopyOnWriteArrayList<String?>()
        val svc = service(InMemoryKeyValueStore()) { results += it }
        svc.setSchedule(com.homecore.server.backup.BackupSchedule(enabled = true, intervalHours = 1, retention = 2, encrypt = true))
        assertFalse(svc.hasSchedulePassword())
        scheduled(svc, this) { results.isNotEmpty() }
        assertTrue(results.isNotEmpty() && results.first() != null, "the failure is reported (for a repair issue)")
        assertTrue(svc.list().isEmpty(), "no unencrypted fallback copy")
        // An empty password file is as good as none.
        Files.writeString(dir.resolve(BackupService.SECRET), "\n")
        assertTrue(svc.list().isEmpty())
    }

    @Test
    fun scheduledBackupKeepsTheExactPasswordAndReportsSuccess() = runTest {
        val results = CopyOnWriteArrayList<String?>()
        val store = InMemoryKeyValueStore()
        val svc = service(store) { results += it }
        val password = "  spaced pass  "
        svc.setSchedulePassword(password)
        svc.setSchedule(com.homecore.server.backup.BackupSchedule(enabled = true, intervalHours = 1, retention = 2, encrypt = true))
        scheduled(svc, this) { svc.list().isNotEmpty() }
        val slug = svc.list().single().slug
        assertTrue(svc.list().single().encrypted)
        // Opens only with the password exactly as saved (surrounding spaces included).
        assertEquals("bad_password", assertFailsWith<BackupException> { svc.stageRestore(slug, "spaced pass".toCharArray()) }.code)
        assertTrue(svc.stageRestore(slug, password.toCharArray()).files > 0)
        assertTrue(results.contains(null))
    }

    // ---- M3: tokens that come with a restore are not trusted

    @Test
    fun restoreRevokesEveryTokenKeepsPasswordsAndListsUserChanges() {
        val store = InMemoryKeyValueStore()
        val tokens = TokenStore(store)
        val legacy = tokens.bootstrapOwner()!!
        val auth = AuthService(store, tokens)
        val code = auth.onboard("Owner", "owner", "owner password", "http://app/")
        val grant = auth.codeGrant(code, "http://app/")
        val principal = auth.authenticate(grant.accessToken)!!
        val longLived = auth.createLongLivedToken(principal, "phone")
        auth.createUser("Bob", "bob", "bob password", Role.USER)
        val before = store.read("server.auth")
        // After "the restore", Bob was an admin in the data before and the owner now has one more user and a role change.
        auth.createUser("Eve", "eve", "eve password", Role.ADMIN)
        val revoked = auth.invalidateAllTokens()
        assertTrue(revoked >= 3, "refresh, long-lived and owner token: $revoked")
        for (t in listOf(grant.accessToken, grant.refreshToken!!, longLived, legacy)) assertNull(auth.authenticate(t), "token must be dead")
        assertFailsWith<com.homecore.server.auth.AuthException> { auth.refreshGrant(grant.refreshToken!!, "http://app/") }
        assertNotNull(auth.passwordGrant("owner", "owner password", "http://app/").accessToken, "the owner signs in with the password")
        assertEquals(0, tokens.count())
        assertNotNull(tokens.bootstrapOwner(), "a new owner token can be issued")
        val changes = auth.describeUserChanges(before)
        assertEquals(listOf("eve: added as admin"), changes)
    }
}

private class FailingStore(val inner: InMemoryKeyValueStore = InMemoryKeyValueStore(), var fail: Boolean = false) : KeyValueStore {
    override fun read(key: String) = inner.read(key)
    override fun write(key: String, value: String) { if (fail) throw java.io.IOException("disk full"); inner.write(key, value) }
}

/** H5, H6, M1, M5 on the mobile companion service. */
class MobileHardeningTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val store = InMemoryKeyValueStore()
    private val runtime = EntityRuntime(store)
    private val center = NotificationCenter(runtime, store).also { it.start() }
    private val presence = PresenceSystem(runtime, store, MutableStateFlow(HomeLocation())).also { it.start(scope) }
    private var clockMs = Instant.parse("2026-12-21T10:00:00Z")
    private val mobile = MobileService(center, presence, store, now = { clockMs })

    @AfterEach
    fun tearDown() { scope.cancel() }

    private fun mobileTargets() = center.targetNames().filter { it.startsWith("mobile_app_") }

    @Test
    fun targetNamesAreBoundedUniqueAndNeverTakeAnotherDevicesName() {
        val long = mobile.register("u1", "device-long-0001", "x".repeat(64), null)
        assertTrue(mobileTargets().all { it.length <= 64 }, mobileTargets().toString())
        val a = mobile.register("u1", "device-aaaa-1111", "Phone", null)
        val b = mobile.register("u2", "device-bbbb-2222", "Phone", null)
        val names = mobileTargets()
        assertEquals(3, names.size)
        assertEquals(3, names.toSet().size)
        assertTrue("mobile_app_phone" in names, "the first keeps the plain name")
        // A target somebody else holds is never replaced by a device's registration.
        var taken = 0
        center.registerTarget("mobile_app_zed") { taken++ }
        mobile.register("u1", "device-zzzz-3333", "Zed", null)
        assertEquals(5, mobileTargets().size)
        runBlocking { center.send("mobile_app_zed", com.homecore.smarthome.notify.NotifyMessage(null, "x")) }
        assertEquals(1, taken, "the foreign target still answers for its own name")
        // Re-registering the same device keeps its name; unregistering frees it.
        mobile.register("u1", a.id, "Phone", null)
        assertEquals(5, mobileTargets().size)
        mobile.unregister("u2", false, b.id)
        assertEquals(4, mobileTargets().size)
        assertNotNull(long)
    }

    @Test
    fun startToleratesOversizedLegacyNamesAndOneBadDevice() {
        val devices = (1..3).map { i -> com.homecore.server.notify.MobileDevice("device-legacy-$i", "n".repeat(300), "u1", "device_tracker.n$i", null, "2026-01-0${i}T00:00:00Z") } +
            com.homecore.server.notify.MobileDevice("device-legacy-4", "", "u1", "device_tracker.e", null, "2026-01-09T00:00:00Z")
        val saved = InMemoryKeyValueStore(mapOf(MobileService.KEY to kotlinx.serialization.json.Json.encodeToString(
            kotlinx.serialization.json.JsonObject.serializer(),
            buildJsonObject { put("version", 1); put("devices", JsonArray(devices.map { d -> buildJsonObject { put("id", d.id); put("name", d.name); put("userId", d.userId); put("tracker", d.tracker); put("registeredAt", d.registeredAt) } })) },
        )))
        val center2 = NotificationCenter(EntityRuntime(saved), saved).also { it.start() }
        val svc = MobileService(center2, PresenceSystem(EntityRuntime(saved), saved, MutableStateFlow(HomeLocation())), saved)
        svc.start()
        val names = center2.targetNames().filter { it.startsWith("mobile_app_") }
        assertEquals(4, names.size, names.toString())
        assertTrue(names.all { it.length <= 64 })
    }

    @Test
    fun aUserCannotHoldMoreThanTenDevices() {
        repeat(MobileService.MAX_DEVICES_PER_USER) { mobile.register("u1", "device-cap-%04d".format(it), "Phone $it", null) }
        assertFailsWith<NotifyException> { mobile.register("u1", "device-cap-9999", "One too many", null) }
        mobile.register("u1", "device-cap-0000", "Renamed", null)   // updating an existing one is fine
        mobile.register("u2", "device-other-1", "Other user", null)
    }

    private fun send(target: String, id: String, data: JsonObject) = runBlocking {
        runtime.services.call("notify", target, JsonObject(mapOf("message" to JsonPrimitive("hi"), "data" to data)), ServiceTarget(), Context(id = id))
    }

    @Test
    fun actionsAreAcceptedOnlyForDeliveredNotificationsAndOffersAndOnlyOnce() = runBlocking<Unit> {
        val d = mobile.register("u1", "device-act-0001", "Pixel", null)
        val seen = CopyOnWriteArrayList<Event>()
        val job = scope.launch(start = CoroutineStart.UNDISPATCHED) { runtime.bus.events.collect { if (it.type == NotificationCenter.ACTION_EVENT) seen += it } }
        val actions = buildJsonObject { put("tag", "door"); put("actions", JsonArray(listOf(buildJsonObject { put("action", "OPEN"); put("title", "Open") }))) }
        send("mobile_app_pixel", "NOTIF-1", actions)

        // Not delivered / not offered / not yours.
        assertFailsWith<NotifyException> { mobile.actionPressed("u1", d.id, "OPEN", "NOTIF-UNKNOWN") }
        assertFailsWith<NotifyException> { mobile.actionPressed("u1", d.id, "DELETE_EVERYTHING", "NOTIF-1") }
        assertFailsWith<NotifyException> { mobile.actionPressed("u1", d.id, "OPEN", null) }
        assertFailsWith<NotifyException> { mobile.actionPressed("u2", d.id, "OPEN", "NOTIF-1") }
        assertTrue(seen.isEmpty())

        mobile.actionPressed("u1", d.id, "OPEN", "NOTIF-1")
        kotlinx.coroutines.delay(100)
        val e = seen.single()
        assertEquals("NOTIF-1", (e.data["notification_id"] as JsonPrimitive).content)
        assertEquals("door", (e.data["tag"] as JsonPrimitive).content, "the tag comes from the delivered notification, not from the phone")
        assertEquals("u1", e.context.userId)
        // Single use.
        assertFailsWith<NotifyException> { mobile.actionPressed("u1", d.id, "OPEN", "NOTIF-1") }

        // Another phone never got NOTIF-2, so it cannot answer it; and the offer expires after 24 hours.
        val other = mobile.register("u1", "device-act-0002", "Tablet", null)
        send("mobile_app_pixel", "NOTIF-2", actions)
        assertFailsWith<NotifyException> { mobile.actionPressed("u1", other.id, "OPEN", "NOTIF-2") }
        clockMs += 25.hours
        assertFailsWith<NotifyException> { mobile.actionPressed("u1", d.id, "OPEN", "NOTIF-2") }
        job.cancel()
    }

    @Test
    fun invalidLocationsAreRefusedBeforeTheThrottleAndNothingChanges() {
        val d = mobile.register("u1", "device-loc-0001", "Pixel", null)
        for ((lat, lon) in listOf(Double.NaN to 1.0, 1.0 to Double.POSITIVE_INFINITY, 95.0 to 1.0, 1.0 to 181.0)) {
            assertFailsWith<NotifyException>("$lat,$lon") { mobile.updateLocation("u1", d.id, lat, lon, 5.0, null) }
        }
        assertFailsWith<NotifyException> { mobile.updateLocation("u1", d.id, 1.0, 1.0, Double.NaN, null) }
        assertFailsWith<NotifyException> { mobile.updateLocation("u1", d.id, 1.0, 1.0, 5.0, 150) }
        assertNull(presence.trackerRecords().single().latitude)
        // The refused attempts did not use up the throttle window.
        assertTrue(mobile.updateLocation("u1", d.id, 10.0, 10.0, 5.0, 50))
    }

    @Test
    fun aFailedSaveLeavesTheTrackerAsItWas() {
        val failing = FailingStore()
        val rt = EntityRuntime(failing)
        val p = PresenceSystem(rt, failing, MutableStateFlow(HomeLocation()))
        val id = p.registerTracker("Pixel", "u1")
        p.reportLocation(id, 10.0, 10.0)
        failing.fail = true
        assertFailsWith<java.io.IOException> { p.reportLocation(id, 20.0, 20.0) }
        failing.fail = false
        assertEquals(10.0, p.trackerRecords().single().latitude, "memory was not changed by the failed write")
    }
}

/** H4: trusted proxies may be CIDR ranges (a compose network gives the proxy an address from a range). */
class TrustedProxyCidrTest {
    private val trusted = com.homecore.server.api.ClientAddress.validateTrustedProxies(listOf("172.30.0.0/24", "10.1.2.3", "fd00::/8"))

    @Test
    fun forwardedForIsBelievedOnlyFromListedRanges() {
        val r = com.homecore.server.api.ClientAddress::resolve
        assertEquals("203.0.113.9", r("172.30.0.2", "203.0.113.9", trusted))
        assertEquals("203.0.113.9", r("172.30.0.254", "203.0.113.9, 172.30.0.2", trusted))
        assertEquals("172.30.1.2", r("172.30.1.2", "203.0.113.9", trusted), "outside the range: the header is ignored")
        assertEquals("203.0.113.9", r("10.1.2.3", "203.0.113.9", trusted))
        assertEquals("203.0.113.9", r("fd12::1", "203.0.113.9", trusted))
        assertFalse(com.homecore.server.api.ClientAddress.isLocal("172.30.0.2", "203.0.113.9", trusted))
        assertTrue(com.homecore.server.api.ClientAddress.isLocal("172.30.0.2", "192.168.1.20", trusted))
    }

    @Test
    fun badRangesAreAConfigurationError() {
        for (bad in listOf("172.30.0.0/33", "172.30.0.0/", "nonsense/8", "172.30.0.0/-1", "example.com")) {
            assertFailsWith<IllegalArgumentException>(bad) { com.homecore.server.api.ClientAddress.validateTrustedProxies(listOf(bad)) }
        }
    }
}
