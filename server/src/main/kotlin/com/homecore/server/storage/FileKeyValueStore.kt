package com.homecore.server.storage

import com.homecore.smarthome.storage.KeyValueStore
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions

/**
 * [KeyValueStore] backed by one JSON file per key inside [dir] (`<key>.json`). Writes go to a temp file that is
 * fsynced and then moved over the target (and the directory is fsynced), so a crash mid-write leaves the previous
 * document intact. Where POSIX permissions exist the directory is `0700` and files are `0600`: they hold token
 * hashes and integration state. Keys must match `[A-Za-z0-9_.-]+` and must not start with `.`; anything else is
 * rejected rather than mapped, so two keys can never share a file.
 */
class FileKeyValueStore(private val dir: Path) : KeyValueStore {
    private val posix = dir.fileSystem.supportedFileAttributeViews().contains("posix")

    init {
        Files.createDirectories(dir)
        if (posix) runCatching { Files.setPosixFilePermissions(dir, DIR_PERMS) }
    }

    @Synchronized
    override fun read(key: String): String? {
        val file = fileFor(key)
        return if (Files.isRegularFile(file)) Files.readString(file, StandardCharsets.UTF_8) else null
    }

    @Synchronized
    override fun write(key: String, value: String) {
        val target = fileFor(key)
        val tmp = target.resolveSibling("${target.fileName}.tmp")
        if (posix) {
            Files.deleteIfExists(tmp)
            Files.createFile(tmp, PosixFilePermissions.asFileAttribute(FILE_PERMS))
        }
        FileChannel.open(tmp, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING).use { ch ->
            val buf = java.nio.ByteBuffer.wrap(value.toByteArray(StandardCharsets.UTF_8))
            while (buf.hasRemaining()) ch.write(buf)
            ch.force(true)
        }
        try {
            Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING)
        }
        syncDirectory()
    }

    private fun syncDirectory() {
        try {
            FileChannel.open(dir, StandardOpenOption.READ).use { it.force(true) }
        } catch (_: IOException) {
            // Not supported on every platform/filesystem; the file itself is already synced.
        } catch (_: UnsupportedOperationException) {
        }
    }

    private fun fileFor(key: String): Path {
        require(VALID_KEY.matches(key) && !key.startsWith(".")) { "Invalid storage key: '$key'" }
        return dir.resolve("$key.json")
    }

    companion object {
        private val VALID_KEY = Regex("[A-Za-z0-9_.\\-]+")
        private val DIR_PERMS = PosixFilePermissions.fromString("rwx------")
        private val FILE_PERMS: Set<PosixFilePermission> = PosixFilePermissions.fromString("rw-------")
    }
}
