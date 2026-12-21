package com.homecore.server.backup

import com.homecore.server.storage.writeSecretFile
import com.homecore.smarthome.storage.KeyValueStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.datetime.Instant
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.security.SecureRandom
import java.sql.DriverManager
import java.util.Base64
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** What a restore may unpack: a corrupt or hostile archive is stopped at the first limit it crosses. */
data class BackupLimits(
    val maxEntries: Int = 20_000,
    val maxTotalBytes: Long = 4L * 1024 * 1024 * 1024,
    val maxEntryBytes: Long = 2L * 1024 * 1024 * 1024,
    /** Unpacked bytes per byte read from the archive; only enforced once more than [ratioFloorBytes] came out. */
    val maxRatio: Long = 200,
    val ratioFloorBytes: Long = 64L * 1024 * 1024,
    val maxPathDepth: Int = 10,
)

/** One backup file in the backups directory. */
data class BackupInfo(val slug: String, val kind: String, val sizeBytes: Long, val createdAt: Instant, val encrypted: Boolean)

@Serializable
data class BackupSchedule(
    val enabled: Boolean = false,
    @SerialName("interval_hours") val intervalHours: Int = 24,
    /** Scheduled backups kept; older ones are deleted. Manual backups are never deleted automatically. */
    val retention: Int = 7,
    /** Encrypt scheduled backups with the saved password (without one they are written unencrypted). */
    val encrypt: Boolean = true,
    @SerialName("last_run_ms") val lastRunMs: Long? = null,
)

@Serializable
private data class ManifestFile(val path: String, val size: Long, val sha256: String)

@Serializable
private data class Manifest(
    val format: Int = 1,
    val app: String = "homecore",
    val version: String,
    @SerialName("created_at") val createdAt: String,
    val kind: String,
    val files: List<ManifestFile>,
)

/** Result of staging a restore: nothing was replaced yet; the next start applies it. */
data class RestorePlan(val slug: String, val files: Int, val bytes: Long, val createdAt: String, val version: String)

/**
 * Backup and restore of the data directory.
 *
 * A backup is a zip (`homecore-<date>-<time>-<kind>.hcbackup`, or `.hcbackup.enc` when encrypted with [BackupCrypto]) of
 * `manifest.json` (every file's size and SHA-256, the server version, the time) and `data/<files>`: the key-value documents
 * (registries, automations, dashboards, auth, HomeKit state, ...) and a consistent snapshot of the SQLite database taken
 * with `VACUUM INTO` while the server runs. Left out: the `backups` directory itself, temp files, the setup code, the owner
 * token file and the backup password. Backups hold credentials (integration passwords, token hashes), so encrypt them.
 *
 * Restore is two steps so a running server never has files swapped under it: [stageRestore] unpacks and verifies the backup
 * into `.restore-staging` (path traversal, zip bombs, wrong password, tampering and hash mismatches are all refused there) and
 * writes `.restore-pending`; [applyPendingRestore] runs first thing at the next start, moves the current files to
 * `.rollback-<time>` and the staged ones into place, and keeps the two latest rollbacks.
 */
class BackupService(
    private val dataDir: Path,
    private val version: String,
    private val clock: () -> Instant = { kotlinx.datetime.Clock.System.now() },
    private val databaseFile: Path? = dataDir.resolve("homecore.db"),
    private val store: KeyValueStore? = null,
    private val limits: BackupLimits = BackupLimits(),
    private val pbkdf2Iterations: Int = BackupCrypto.DEFAULT_ITERATIONS,
    private val onRestoreStaged: () -> Unit = {},
    /** Told when a scheduled backup failed (a message) or worked again (null), so the failure can show up as a repair issue. */
    private val onScheduleResult: (String?) -> Unit = {},
) {
    private val log = LoggerFactory.getLogger("homecore.server.backup")
    private val dir: Path = dataDir.resolve(BACKUP_DIR)
    private val mutex = Mutex()
    private val tokens = HashMap<String, Pair<String, Instant>>()
    private val changed = Channel<Unit>(Channel.CONFLATED)

    // ------------------------------------------------------------------ listing

    fun list(): List<BackupInfo> {
        if (!Files.isDirectory(dir)) return emptyList()
        return Files.list(dir).use { s ->
            s.toList().mapNotNull { f ->
                val m = NAME.matchEntire(f.fileName.toString()) ?: return@mapNotNull null
                if (!Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS)) return@mapNotNull null
                BackupInfo(f.fileName.toString(), m.groupValues[3], Files.size(f), parseStamp(m.groupValues[1], m.groupValues[2]), f.fileName.toString().endsWith(".enc"))
            }
        }.sortedByDescending { it.slug }
    }

    /** The file of backup [slug] (a name, never a path); [BackupException] `not_found` otherwise. */
    fun file(slug: String): Path {
        if (!NAME.matches(slug)) throw BackupException("not_found", "Backup not found")
        val f = dir.resolve(slug)
        if (!Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS)) throw BackupException("not_found", "Backup not found")
        return f
    }

    fun delete(slug: String) {
        Files.delete(file(slug))
    }

    // ------------------------------------------------------------------ create

    /** Writes a new backup; [password] non-null encrypts it. */
    suspend fun create(kind: String = "manual", password: CharArray? = null): BackupInfo = mutex.withLock {
        require(kind == "manual" || kind == "scheduled") { "Invalid kind" }
        withContext(Dispatchers.IO) { createNow(kind, password) }
    }

    private fun createNow(kind: String, password: CharArray?): BackupInfo {
        ensureDir()
        val now = clock()
        val encrypted = password != null && password.isNotEmpty()
        val stamp = stamp(now)
        var name: String
        var n = 0
        do { name = "homecore-$stamp-$kind${if (n == 0) "" else "-$n"}.hcbackup" + if (encrypted) ".enc" else ""; n++ } while (Files.exists(dir.resolve(name)))
        val target = dir.resolve(name)
        val tmpDb = Files.createTempFile(dir, ".snapshot-", ".db.tmp")
        val tmp = Files.createTempFile(dir, ".backup-", ".tmp")
        try {
            val dbSnapshot = databaseFile?.takeIf { Files.isRegularFile(it) }?.let { snapshot(it, tmpDb); tmpDb }
            val files = collectFiles()
            Files.newOutputStream(tmp).use { raw ->
                val sink: OutputStream = if (encrypted) BackupCrypto.encrypt(BufferedOutputStream(raw), password!!, pbkdf2Iterations) else BufferedOutputStream(raw)
                ZipOutputStream(sink).use { zip ->
                    zip.setLevel(Deflater.DEFAULT_COMPRESSION)
                    val manifestFiles = ArrayList<ManifestFile>()
                    fun add(relative: String, source: Path) {
                        val digest = MessageDigest.getInstance("SHA-256")
                        var size = 0L
                        zip.putNextEntry(ZipEntry("$DATA_PREFIX$relative"))
                        Files.newInputStream(source).use { input ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                val r = input.read(buf)
                                if (r < 0) break
                                digest.update(buf, 0, r)
                                zip.write(buf, 0, r)
                                size += r
                            }
                        }
                        zip.closeEntry()
                        manifestFiles += ManifestFile(relative, size, hex(digest.digest()))
                    }
                    files.forEach { (relative, source) -> add(relative, source) }
                    if (dbSnapshot != null) add(databaseFile!!.fileName.toString(), dbSnapshot)
                    zip.putNextEntry(ZipEntry(MANIFEST))
                    zip.write(json.encodeToString(Manifest.serializer(), Manifest(version = version, createdAt = now.toString(), kind = kind, files = manifestFiles)).toByteArray())
                    zip.closeEntry()
                }
            }
            restrict(tmp)
            Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE)
        } finally {
            Files.deleteIfExists(tmp)
            Files.deleteIfExists(tmpDb)
        }
        return BackupInfo(name, kind, Files.size(target), now, encrypted)
    }

    /** Every file of the data directory a backup carries, as (relative path with `/`, file). */
    private fun collectFiles(): List<Pair<String, Path>> {
        val out = ArrayList<Pair<String, Path>>()
        Files.walk(dataDir, 8).use { s ->
            s.forEach { p ->
                if (p == dataDir || !Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) return@forEach
                val rel = dataDir.relativize(p).joinToString("/")
                if (!excluded(rel)) out += rel to p
            }
        }
        return out.sortedBy { it.first }
    }

    private fun snapshot(db: Path, into: Path) {
        Files.deleteIfExists(into)
        DriverManager.getConnection("jdbc:sqlite:${db.toAbsolutePath()}").use { c ->
            c.createStatement().use { it.execute("VACUUM INTO '${into.toAbsolutePath().toString().replace("'", "''")}'") }
        }
    }

    // ------------------------------------------------------------------ download tokens

    /** A one-use token for `GET /api/backup/download/<token>`; valid for [TOKEN_TTL]. Tokens are never persisted. */
    @Synchronized
    fun createDownloadToken(slug: String): String {
        file(slug)
        val now = clock()
        tokens.entries.removeAll { it.value.second <= now }
        val bytes = ByteArray(24).also(SecureRandom()::nextBytes)
        val token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        tokens[token] = slug to (now + TOKEN_TTL)
        return token
    }

    /** The backup file the token grants (and burns the token); null when unknown, used or expired. */
    @Synchronized
    fun redeemDownloadToken(token: String): Path? {
        val (slug, expires) = tokens.remove(token) ?: return null
        if (expires <= clock()) return null
        return runCatching { file(slug) }.getOrNull()
    }

    // ------------------------------------------------------------------ restore

    /**
     * Verifies backup [slug] and stages it for the next start. Throws [BackupException]: `not_found`, `bad_password`
     * (or `password_required`), `corrupt` (damaged, tampered, hash mismatch), `unsafe` (path traversal, bad entries),
     * `too_large` (a limit), `incompatible` (made by a newer server).
     */
    suspend fun stageRestore(slug: String, password: CharArray?): RestorePlan = mutex.withLock {
        withContext(Dispatchers.IO) {
            val file = file(slug)
            val staging = dataDir.resolve(STAGING)
            deleteTree(staging)
            Files.createDirectories(staging)
            restrictDir(staging)
            try {
                val plan = unpack(file, password, staging, slug)
                writeSecretFile(dataDir.resolve(MARKER), json.encodeToString(Marker.serializer(), Marker(STAGING, slug, clock().toString())))
                plan
            } catch (e: BackupException) {
                deleteTree(staging)
                throw e
            } catch (e: IOException) {
                deleteTree(staging)
                throw BackupException("corrupt", "The backup cannot be read")
            } catch (e: RuntimeException) {
                deleteTree(staging)
                throw BackupException("corrupt", "The backup cannot be read")
            }
        }.also { onRestoreStaged() }
    }

    /** True when a verified restore waits for the next start. */
    fun restorePending(): Boolean = Files.exists(dataDir.resolve(MARKER))

    fun cancelRestore() {
        Files.deleteIfExists(dataDir.resolve(MARKER))
        deleteTree(dataDir.resolve(STAGING))
    }

    private fun unpack(file: Path, password: CharArray?, staging: Path, slug: String): RestorePlan {
        val head = ByteArray(8)
        val encrypted = Files.newInputStream(file).use { it.read(head) >= 8 && BackupCrypto.isEncrypted(head) }
        if (encrypted && (password == null || password.isEmpty())) throw BackupException("password_required", "This backup is encrypted: a password is required")
        val counter = CountingInput(BufferedInputStream(Files.newInputStream(file)))
        val source: InputStream = if (encrypted) BackupCrypto.decrypt(counter, password!!) else counter
        val seen = HashMap<String, Pair<Long, String>>()
        var manifest: Manifest? = null
        var entries = 0
        var total = 0L
        ZipInputStream(source).use { zip ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val entry = zip.nextEntry ?: break
                if (++entries > limits.maxEntries) throw BackupException("too_large", "The backup has too many files")
                val name = entry.name
                if (entry.isDirectory) continue
                if (name == MANIFEST) {
                    val bytes = readLimited(zip, 4L * 1024 * 1024)
                    manifest = try { json.decodeFromString(Manifest.serializer(), String(bytes, Charsets.UTF_8)) } catch (e: Exception) { throw BackupException("corrupt", "The backup manifest is damaged") }
                    continue
                }
                if (!name.startsWith(DATA_PREFIX)) throw BackupException("unsafe", "Unexpected entry in the backup")
                val relative = safeRelative(name.removePrefix(DATA_PREFIX))
                if (seen.containsKey(relative)) throw BackupException("unsafe", "Duplicate entry in the backup")
                val dest = staging.resolve(relative).normalize()
                if (!dest.startsWith(staging)) throw BackupException("unsafe", "Entry escapes the data directory")
                dest.parent?.let { mkdirsPrivate(staging, it) }
                val digest = MessageDigest.getInstance("SHA-256")
                var size = 0L
                createPrivateFile(dest)
                Files.newOutputStream(dest).use { out ->
                    while (true) {
                        val r = zip.read(buf)
                        if (r < 0) break
                        size += r
                        total += r
                        if (size > limits.maxEntryBytes || total > limits.maxTotalBytes) throw BackupException("too_large", "The backup unpacks to more than the allowed size")
                        // Zip bomb: far more data out than came in.
                        if (total > limits.ratioFloorBytes && total / maxOf(1L, counter.count) > limits.maxRatio) throw BackupException("too_large", "The backup compresses suspiciously well (zip bomb?)")
                        digest.update(buf, 0, r)
                        out.write(buf, 0, r)
                    }
                }
                seen[relative] = size to hex(digest.digest())
            }
        }
        val m = manifest ?: throw BackupException("corrupt", "The backup has no manifest")
        if (m.app != "homecore" || m.format != 1) throw BackupException("incompatible", "Not a HomeCore backup this server understands")
        if (major(m.version) > major(version)) throw BackupException("incompatible", "The backup was made by a newer server (${m.version})")
        if (m.files.map { it.path }.toSet().size != m.files.size) throw BackupException("corrupt", "The backup manifest lists a file twice")
        if (m.files.size != seen.size || m.files.any { f -> seen[f.path] != (f.size to f.sha256) }) throw BackupException("corrupt", "The backup does not match its manifest (modified or damaged)")
        return RestorePlan(slug, seen.size, total, m.createdAt, m.version)
    }

    private fun readLimited(input: InputStream, max: Long): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (true) {
            val r = input.read(buf)
            if (r < 0) break
            if (out.size() + r > max) throw BackupException("too_large", "Manifest is too large")
            out.write(buf, 0, r)
        }
        return out.toByteArray()
    }

    private fun safeRelative(raw: String): String {
        if (raw.isEmpty() || raw.length > 255 || raw.startsWith("/") || '\\' in raw || '\u0000' in raw || ':' in raw) throw BackupException("unsafe", "Unsafe path in the backup")
        val parts = raw.split('/')
        if (parts.size > limits.maxPathDepth || parts.any { it.isEmpty() || it == "." || it == ".." }) throw BackupException("unsafe", "Unsafe path in the backup")
        if ((excluded(raw) && raw != DB_NAME) || parts[0].startsWith(".")) throw BackupException("unsafe", "Unexpected file in the backup")
        return raw
    }

    // ------------------------------------------------------------------ schedule

    fun schedule(): BackupSchedule =
        store?.read(SCHEDULE_KEY)?.let { runCatching { json.decodeFromString(BackupSchedule.serializer(), it) }.getOrNull() } ?: BackupSchedule()

    fun hasSchedulePassword(): Boolean = Files.isRegularFile(dataDir.resolve(SECRET))

    fun setSchedule(s: BackupSchedule) {
        require(s.intervalHours in 1..720) { "interval_hours must be between 1 and 720" }
        require(s.retention in 1..365) { "retention must be between 1 and 365" }
        store?.write(SCHEDULE_KEY, json.encodeToString(BackupSchedule.serializer(), s))
        changed.trySend(Unit)
    }

    /** Saves (or, with null/empty, removes) the password scheduled backups are encrypted with. It is not part of any backup. */
    fun setSchedulePassword(password: String?) {
        val f = dataDir.resolve(SECRET)
        if (password.isNullOrEmpty()) Files.deleteIfExists(f) else {
            require(password.length in 8..256) { "The password needs at least 8 characters" }
            writeSecretFile(f, password)
        }
    }

    /** Runs scheduled backups: one every `interval_hours` after the last, then prunes beyond `retention`. */
    fun start(scope: CoroutineScope) {
        scope.launch {
            while (true) {
                val s = schedule()
                var wait: Duration = 1.hours
                if (s.enabled) {
                    val now = clock()
                    val last = s.lastRunMs?.let { Instant.fromEpochMilliseconds(it) }
                    val due = last?.plus(s.intervalHours.hours) ?: now
                    if (now >= due) {
                        runCatching {
                            // Encryption was asked for: never fall back to an unencrypted copy, fail loudly instead.
                            val pw = if (s.encrypt) (readSchedulePassword() ?: throw BackupException("password_required", "Encrypted scheduled backups need a readable password, but none could be read")) else null
                            create("scheduled", pw?.toCharArray())
                            prune(s.retention)
                            onScheduleResult(null)
                        }.onFailure {
                            if (it is kotlinx.coroutines.CancellationException) throw it
                            log.error("Scheduled backup failed", it)
                            runCatching { onScheduleResult((it.message ?: it.javaClass.simpleName).take(200)) }
                        }
                        setScheduleRun(clock())
                        continue
                    }
                    wait = (due - now).coerceAtMost(1.hours)
                }
                withTimeoutOrNull(wait) { changed.receive() }
            }
        }
    }

    private fun setScheduleRun(at: Instant) {
        store?.write(SCHEDULE_KEY, json.encodeToString(BackupSchedule.serializer(), schedule().copy(lastRunMs = at.toEpochMilliseconds())))
    }

    /** The saved password exactly as written (only the newline the file ends with is removed: spaces may belong to it); null when missing, empty or unreadable. */
    private fun readSchedulePassword(): String? =
        runCatching { Files.readString(dataDir.resolve(SECRET)).removeSuffix("\n").ifEmpty { null } }.getOrNull()

    /** Deletes the oldest scheduled backups beyond [keep]. */
    fun prune(keep: Int) {
        list().filter { it.kind == "scheduled" }.drop(keep).forEach { runCatching { Files.deleteIfExists(dir.resolve(it.slug)) } }
    }

    // ------------------------------------------------------------------ helpers

    private fun ensureDir() {
        Files.createDirectories(dir)
        runCatching { Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------")) }
    }

    private fun restrictDir(d: Path) { runCatching { Files.setPosixFilePermissions(d, PosixFilePermissions.fromString("rwx------")) } }

    /** Creates [d] and the missing directories above it up to [root], each `0700`. */
    private fun mkdirsPrivate(root: Path, d: Path) {
        var cur: Path? = d
        val missing = ArrayList<Path>()
        while (cur != null && cur != root && !Files.exists(cur)) { missing.add(cur); cur = cur.parent }
        Files.createDirectories(d)
        missing.forEach(::restrictDir)
    }

    /** Creates the empty file [f] as `0600` (so unpacked secrets are never readable by others, not even briefly). */
    private fun createPrivateFile(f: Path) {
        try {
            Files.createFile(f, java.nio.file.attribute.PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
        } catch (e: UnsupportedOperationException) {
            Files.createFile(f)
        }
    }

    private fun restrict(f: Path) { runCatching { Files.setPosixFilePermissions(f, PosixFilePermissions.fromString("rw-------")) } }

    private class CountingInput(input: InputStream) : FilterInputStream(input) {
        var count = 0L
        override fun read(): Int = super.read().also { if (it >= 0) count++ }
        override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { if (it > 0) count += it }
    }

    @Serializable
    private data class Marker(val staging: String, val slug: String, val at: String)

    companion object {
        const val BACKUP_DIR = "backups"
        const val STAGING = ".restore-staging"
        const val MARKER = ".restore-pending"
        const val SECRET = "backup.secret"
        const val SCHEDULE_KEY = "server.backup_schedule"
        const val IDENTITY_FILE = "identity.key"
        private const val MANIFEST = "manifest.json"
        private const val DB_NAME = "homecore.db"
        private const val DATA_PREFIX = "data/"
        val TOKEN_TTL: Duration = 60.seconds
        private val NAME = Regex("homecore-(\\d{8})-(\\d{6})-(manual|scheduled)(?:-\\d+)?\\.hcbackup(?:\\.enc)?")
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

        /** Files (relative to the data directory, `/` separated) a backup does not carry. */
        fun excluded(rel: String): Boolean {
            val top = rel.substringBefore('/')
            val name = rel.substringAfterLast('/')
            // Top-level dot files are the server's own working files (staging, rollbacks, snapshots); a restore refuses them, so a backup must not carry them.
            return top == BACKUP_DIR || top.startsWith(".") ||
                name.endsWith(".tmp") || name == IDENTITY_FILE || name.startsWith("homecore.db") || name == "owner_token.txt" || name == SECRET ||
                name.startsWith("setup_code")
        }

        private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
        private fun major(v: String) = v.substringBefore('.').toIntOrNull() ?: 0

        private fun stamp(t: Instant): String = t.toLocalDateTime(TimeZone.UTC).let {
            "%04d%02d%02d-%02d%02d%02d".format(it.year, it.monthNumber, it.dayOfMonth, it.hour, it.minute, it.second)
        }

        private fun parseStamp(date: String, time: String): Instant = runCatching {
            Instant.parse("${date.substring(0, 4)}-${date.substring(4, 6)}-${date.substring(6, 8)}T${time.substring(0, 2)}:${time.substring(2, 4)}:${time.substring(4, 6)}Z")
        }.getOrDefault(Instant.fromEpochSeconds(0))

        /** The newest `.rollback-*` copy of [name] (what a restore replaced), for comparing before and after; null when there is none. */
        fun rollbackFile(dataDir: Path, name: String): Path? {
            if (!Files.isDirectory(dataDir)) return null
            return Files.list(dataDir).use { s -> s.toList() }
                .filter { it.fileName.toString().startsWith(".rollback-") }.sortedByDescending { it.fileName.toString() }
                .map { it.resolve(name) }.firstOrNull { Files.isRegularFile(it) }
        }

        fun deleteTree(p: Path) {
            if (!Files.exists(p, LinkOption.NOFOLLOW_LINKS)) return
            Files.walk(p).use { s -> s.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.delete(it) } } }
        }

        /**
         * Call first thing at start-up, before anything opens the data directory: applies a staged restore. The current
         * files move to `.rollback-<time>` (the two latest are kept) and the staged ones take their place. If anything fails
         * half-way the moves are undone and the exception propagates (the marker stays so the problem is visible).
         * Returns true when a restore was applied.
         */
        fun applyPendingRestore(dataDir: Path, now: Instant = kotlinx.datetime.Clock.System.now()): Boolean {
            val marker = dataDir.resolve(MARKER)
            if (!Files.isRegularFile(marker)) return false
            val staging = dataDir.resolve(STAGING)
            if (!Files.isDirectory(staging, LinkOption.NOFOLLOW_LINKS)) {
                Files.deleteIfExists(marker)
                return false
            }
            val rollback = dataDir.resolve(".rollback-${stamp(now)}")
            Files.createDirectories(rollback)
            runCatching { Files.setPosixFilePermissions(rollback, PosixFilePermissions.fromString("rwx------")) }
            val movedOut = ArrayList<Path>()
            val movedIn = ArrayList<Path>()
            try {
                Files.list(dataDir).use { s ->
                    s.toList().forEach { p ->
                        val n = p.fileName.toString()
                        if (n == BACKUP_DIR || n == MARKER || n == STAGING || n.startsWith(".rollback") || n == "owner_token.txt" || n == SECRET || n == IDENTITY_FILE || n.startsWith("setup_code")) return@forEach
                        Files.move(p, rollback.resolve(n), StandardCopyOption.ATOMIC_MOVE)
                        movedOut.add(p)
                    }
                }
                Files.list(staging).use { s ->
                    s.toList().forEach { p ->
                        val target = dataDir.resolve(p.fileName.toString())
                        Files.move(p, target, StandardCopyOption.ATOMIC_MOVE)
                        movedIn.add(target)
                    }
                }
            } catch (e: Exception) {
                movedIn.forEach { runCatching { Files.move(it, staging.resolve(it.fileName.toString()), StandardCopyOption.ATOMIC_MOVE) } }
                movedOut.forEach { runCatching { Files.move(rollback.resolve(it.fileName.toString()), it, StandardCopyOption.ATOMIC_MOVE) } }
                throw e
            }
            deleteTree(staging)
            Files.deleteIfExists(marker)
            Files.list(dataDir).use { s -> s.toList() }.filter { it.fileName.toString().startsWith(".rollback-") }.sortedBy { it.fileName.toString() }.dropLast(2).forEach(::deleteTree)
            return true
        }
    }
}
