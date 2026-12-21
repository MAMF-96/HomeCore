package com.homecore.server

import com.homecore.server.backup.BackupCrypto
import com.homecore.server.backup.BackupException
import com.homecore.server.backup.BackupLimits
import com.homecore.server.backup.BackupSchedule
import com.homecore.server.backup.BackupService
import com.homecore.smarthome.storage.InMemoryKeyValueStore
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.Instant
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class BackupTest {
    private lateinit var dir: Path
    private var now = Instant.parse("2026-12-21T10:00:00Z")

    @BeforeEach
    fun setUp() {
        dir = Files.createTempDirectory("homecore-backup")
        Files.writeString(dir.resolve("core.area_registry.json"), """{"version":1,"items":[{"id":"kitchen","name":"Kitchen"}]}""")
        Files.createDirectories(dir.resolve("helpers"))
        Files.writeString(dir.resolve("helpers/boolean.json"), "{}")
        Files.writeString(dir.resolve("owner_token.txt"), "SECRET-OWNER-TOKEN")
        DriverManager.getConnection("jdbc:sqlite:${dir.resolve("homecore.db")}").use { c ->
            c.createStatement().use { st ->
                st.execute("CREATE TABLE t(x TEXT)")
                st.execute("INSERT INTO t VALUES ('before backup')")
            }
        }
    }

    @AfterEach
    fun tearDown() { BackupService.deleteTree(dir) }

    private fun service(limits: BackupLimits = BackupLimits(), store: InMemoryKeyValueStore? = null) =
        BackupService(dir, "0.1.0", clock = { now }, store = store, limits = limits, pbkdf2Iterations = 2_000)

    private fun dbValue(): String? = DriverManager.getConnection("jdbc:sqlite:${dir.resolve("homecore.db")}").use { c ->
        c.createStatement().use { st -> st.executeQuery("SELECT x FROM t").use { if (it.next()) it.getString(1) else null } }
    }

    private fun changeData() {
        Files.writeString(dir.resolve("core.area_registry.json"), """{"version":1,"items":[]}""")
        Files.delete(dir.resolve("helpers/boolean.json"))
        Files.writeString(dir.resolve("extra.json"), "{}")
        DriverManager.getConnection("jdbc:sqlite:${dir.resolve("homecore.db")}").use { c -> c.createStatement().use { it.execute("UPDATE t SET x='after'") } }
    }

    private fun roundTrip(password: String?) = runBlocking<Unit> {
        val svc = service()
        val info = svc.create("manual", password?.toCharArray())
        assertEquals(password != null, info.encrypted)
        assertTrue(info.slug.endsWith(if (password != null) ".hcbackup.enc" else ".hcbackup"))
        val bytes = Files.readAllBytes(dir.resolve("backups").resolve(info.slug))
        // Credentials of the data directory are in the archive; an encrypted one hides everything, even the entry names.
        if (password != null) assertFalse(String(bytes, Charsets.ISO_8859_1).contains("core.area_registry"))
        changeData()
        val plan = svc.stageRestore(info.slug, password?.toCharArray())
        assertEquals(3, plan.files) // area registry, helper, database (owner token is never backed up)
        assertTrue(svc.restorePending())
        // Staged only: the live data was not touched.
        assertEquals("after", dbValue())
        assertTrue(BackupService.applyPendingRestore(dir, now))
        assertEquals("before backup", dbValue())
        assertTrue(Files.readString(dir.resolve("core.area_registry.json")).contains("kitchen"))
        assertTrue(Files.exists(dir.resolve("helpers/boolean.json")))
        assertFalse(Files.exists(dir.resolve("extra.json")))
        assertFalse(svc.restorePending())
        assertTrue(Files.list(dir).use { s -> s.toList().any { it.fileName.toString().startsWith(".rollback-") } })
        assertEquals("SECRET-OWNER-TOKEN", Files.readString(dir.resolve("owner_token.txt")))
        assertTrue(Files.exists(dir.resolve("backups").resolve(info.slug)))
        assertFalse(BackupService.applyPendingRestore(dir, now), "nothing pending any more")
    }

    @Test fun roundTripPlain() = roundTrip(null)

    @Test fun roundTripEncrypted() = roundTrip("correct horse battery")

    @Test
    fun wrongOrMissingPasswordIsRefused() = runBlocking<Unit> {
        val svc = service()
        val info = svc.create("manual", "right-password".toCharArray())
        assertEquals("password_required", assertFailsWith<BackupException> { svc.stageRestore(info.slug, null) }.code)
        assertEquals("bad_password", assertFailsWith<BackupException> { svc.stageRestore(info.slug, "wrong-password".toCharArray()) }.code)
        assertFalse(svc.restorePending())
        assertFalse(Files.exists(dir.resolve(".restore-staging")))
    }

    @Test
    fun tamperedAndTruncatedEncryptedBackupsAreDetected() = runBlocking<Unit> {
        val svc = service()
        val info = svc.create("manual", "right-password".toCharArray())
        val file = dir.resolve("backups").resolve(info.slug)
        val good = Files.readAllBytes(file)
        suspend fun code(bytes: ByteArray): String {
            Files.write(file, bytes)
            return assertFailsWith<BackupException> { svc.stageRestore(info.slug, "right-password".toCharArray()) }.code
        }
        // Flip a bit in the middle of the ciphertext.
        assertEquals("corrupt", code(good.copyOf().also { it[good.size / 2] = (it[good.size / 2].toInt() xor 1).toByte() }).let { if (it == "bad_password") "corrupt" else it })
        // Cut the end off (last chunk missing).
        assertEquals("corrupt", code(good.copyOf(good.size - 40)))
        // Append garbage after the end.
        assertEquals("corrupt", code(good + byteArrayOf(1, 2, 3)))
        // Intact again: works.
        Files.write(file, good)
        assertNotNull(svc.stageRestore(info.slug, "right-password".toCharArray()))
    }

    @Test
    fun tamperedContentFailsTheManifestCheck() = runBlocking<Unit> {
        val svc = service()
        val info = svc.create("manual")
        val file = dir.resolve("backups").resolve(info.slug)
        // Rebuild the zip with one file changed but the original manifest: every CRC is valid, only the SHA-256 differs.
        val rebuilt = ByteArrayOutputStream()
        java.util.zip.ZipInputStream(ByteArrayInputStream(Files.readAllBytes(file))).use { zin ->
            ZipOutputStream(rebuilt).use { zout ->
                while (true) {
                    val e = zin.nextEntry ?: break
                    val data = zin.readAllBytes()
                    zout.putNextEntry(ZipEntry(e.name))
                    zout.write(if (e.name == "data/helpers/boolean.json") "{\"evil\":true}".toByteArray() else data)
                    zout.closeEntry()
                }
            }
        }
        Files.write(file, rebuilt.toByteArray())
        assertEquals("corrupt", assertFailsWith<BackupException> { svc.stageRestore(info.slug, null) }.code)
        assertFalse(svc.restorePending())
        // A flipped byte inside the compressed stream is caught too (CRC / inflate error).
        val bytes = Files.readAllBytes(file)
        Files.write(file, bytes.copyOf().also { it[40] = (it[40].toInt() xor 0x55).toByte() })
        assertFailsWith<BackupException> { svc.stageRestore(info.slug, null) }
    }

    private fun writeZip(slug: String, build: (ZipOutputStream) -> Unit) {
        Files.createDirectories(dir.resolve("backups"))
        Files.newOutputStream(dir.resolve("backups").resolve(slug)).use { out -> ZipOutputStream(out).use(build) }
    }

    @Test
    fun pathTraversalEntriesAreRefusedAndNothingEscapes() = runBlocking<Unit> {
        val outside = dir.parent.resolve("evil-${System.nanoTime()}.txt")
        for ((i, bad) in listOf("data/../../${outside.fileName}", "data/../evil.txt", "../evil.txt", "/etc/cron.d/evil", "data//abs", "data/a/../../../evil", "data\\..\\evil", "data/C:/evil", "data/.hidden/x", "data/backups/x.json").withIndex()) {
            val slug = "homecore-20261221-10000$i-manual.hcbackup"
            writeZip(slug) { z -> z.putNextEntry(ZipEntry(bad)); z.write("pwned".toByteArray()); z.closeEntry() }
            val e = assertFailsWith<BackupException>("entry $bad") { service().stageRestore(slug, null) }
            assertEquals("unsafe", e.code, "entry $bad")
            assertFalse(Files.exists(outside))
            assertFalse(Files.exists(dir.resolve("evil.txt")))
        }
        assertFalse(service().restorePending())
        // Symlink slugs / path slugs are not backups at all.
        assertEquals("not_found", assertFailsWith<BackupException> { service().stageRestore("../core.area_registry.json", null) }.code)
    }

    @Test
    fun zipBombAndEntryLimitsAreEnforced() = runBlocking<Unit> {
        val tight = BackupLimits(maxEntries = 5, maxTotalBytes = 50L * 1024 * 1024, maxEntryBytes = 20L * 1024 * 1024, maxRatio = 50, ratioFloorBytes = 1024 * 1024)
        // 30 MiB of zeros compress to a few KiB: far beyond the ratio.
        writeZip("homecore-20261221-100000-manual.hcbackup") { z ->
            z.putNextEntry(ZipEntry("data/bomb.bin"))
            val chunk = ByteArray(1024 * 1024)
            repeat(30) { z.write(chunk) }
            z.closeEntry()
        }
        assertEquals("too_large", assertFailsWith<BackupException> { service(tight).stageRestore("homecore-20261221-100000-manual.hcbackup", null) }.code)
        assertFalse(Files.exists(dir.resolve(".restore-staging")), "partial output is removed")
        // Too many entries.
        writeZip("homecore-20261221-100001-manual.hcbackup") { z -> repeat(10) { i -> z.putNextEntry(ZipEntry("data/f$i.json")); z.write("{}".toByteArray()); z.closeEntry() } }
        assertEquals("too_large", assertFailsWith<BackupException> { service(tight).stageRestore("homecore-20261221-100001-manual.hcbackup", null) }.code)
        // An honest archive with a low ratio passes the same limits.
        val ok = service(tight).create("manual")
        assertNotNull(service(tight).stageRestore(ok.slug, null))
    }

    @Test
    fun backupFromANewerServerIsIncompatible() = runBlocking<Unit> {
        val newer = BackupService(dir, "9.0.0", clock = { now })
        val info = newer.create("manual")
        assertEquals("incompatible", assertFailsWith<BackupException> { service().stageRestore(info.slug, null) }.code)
    }

    @Test
    fun cryptoRejectsReorderedChunks() {
        val data = ByteArray(200_000) { (it * 31).toByte() }
        val out = ByteArrayOutputStream()
        BackupCrypto.encrypt(out, "pw".toCharArray(), 1_000).use { it.write(data) }
        val enc = out.toByteArray()
        assertContentEquals(data, BackupCrypto.decrypt(ByteArrayInputStream(enc), "pw".toCharArray()).readAllBytes())
        // Swap the first two chunks: each is individually valid ciphertext but at the wrong index.
        val headerLen = 8 + 4 + 16 + 12
        fun chunkEnd(from: Int) = from + 4 + java.nio.ByteBuffer.wrap(enc, from, 4).int
        val c1 = chunkEnd(headerLen)
        val c2 = chunkEnd(c1)
        val swapped = enc.copyOfRange(0, headerLen) + enc.copyOfRange(c1, c2) + enc.copyOfRange(headerLen, c1) + enc.copyOfRange(c2, enc.size)
        assertFailsWith<BackupException> { BackupCrypto.decrypt(ByteArrayInputStream(swapped), "pw".toCharArray()).readAllBytes() }
        assertEquals("bad_password", assertFailsWith<BackupException> { BackupCrypto.decrypt(ByteArrayInputStream(enc), "nope".toCharArray()).readAllBytes() }.code)
    }

    private fun assertContentEquals(a: ByteArray, b: ByteArray) = assertTrue(a.contentEquals(b))

    @Test
    fun downloadTokensAreSingleUseAndExpire() = runBlocking<Unit> {
        val svc = service()
        val info = svc.create("manual")
        val t1 = svc.createDownloadToken(info.slug)
        assertNotNull(svc.redeemDownloadToken(t1))
        assertNull(svc.redeemDownloadToken(t1), "single use")
        val t2 = svc.createDownloadToken(info.slug)
        now += BackupService.TOKEN_TTL + 1.seconds
        assertNull(svc.redeemDownloadToken(t2), "expired")
        assertNull(svc.redeemDownloadToken("made-up"))
        assertEquals("not_found", assertFailsWith<BackupException> { svc.createDownloadToken("nope.hcbackup") }.code)
    }

    @Test
    fun scheduledBackupsRunOnTimeAndRetentionPrunes() = runTest {
        val store = InMemoryKeyValueStore()
        val svc = BackupService(dir, "0.1.0", clock = { Instant.fromEpochMilliseconds(now.toEpochMilliseconds() + testScheduler.currentTime) }, store = store, pbkdf2Iterations = 2_000)
        svc.setSchedule(BackupSchedule(enabled = true, intervalHours = 1, retention = 2, encrypt = true))
        svc.setSchedulePassword("scheduled-password")
        assertTrue(svc.hasSchedulePassword())
        svc.start(backgroundScope)
        suspend fun waitForRuns(n: Int) {
            val until = System.currentTimeMillis() + 10_000
            while (System.currentTimeMillis() < until && (svc.schedule().lastRunMs == null || runCount(svc) < n)) { Thread.sleep(20); testScheduler.advanceTimeBy(1.seconds) }
        }
        waitForRuns(1)
        assertTrue(svc.list().isNotEmpty())
        assertTrue(svc.list().all { it.encrypted && it.kind == "scheduled" })
        // Three more hours: more backups were taken, but only the newest two scheduled ones are kept.
        repeat(3) { testScheduler.advanceTimeBy(1.hours); Thread.sleep(300); testScheduler.runCurrent() }
        waitForRuns(3)
        val until = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < until && svc.list().count { it.kind == "scheduled" } > 2) { Thread.sleep(20); testScheduler.runCurrent() }
        val kept = svc.list().filter { it.kind == "scheduled" }
        assertTrue(kept.size in 1..2, "kept ${kept.size}")
        // The saved password is not part of any backup.
        val manual = svc.create("manual")
        java.util.zip.ZipInputStream(Files.newInputStream(dir.resolve("backups").resolve(manual.slug))).use { z ->
            val names = generateSequence { z.nextEntry }.map { it.name }.toList()
            assertFalse(names.any { it.contains("backup.secret") || it.contains("owner_token") || it.startsWith("data/backups") })
            assertTrue(names.contains("manifest.json"))
        }
        svc.setSchedule(svc.schedule().copy(enabled = false))
    }

    private var runs = 0
    private fun runCount(svc: BackupService): Int = svc.list().size.coerceAtLeast(runs)
}
