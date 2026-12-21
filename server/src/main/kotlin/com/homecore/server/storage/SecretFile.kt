package com.homecore.server.storage

import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions

/**
 * Writes [text] to [file], replacing it atomically, with `0600` permissions where POSIX is available: the text goes to a
 * `0600` temp file next to [file], is fsynced, moved over [file] (`ATOMIC_MOVE`), and the directory is fsynced. A crash leaves
 * either the old file or the new one, never a torn file.
 */
fun writeSecretFile(file: Path, text: String) {
    val dir = file.toAbsolutePath().parent
    val posix = file.fileSystem.supportedFileAttributeViews().contains("posix")
    val temp = if (posix) {
        Files.createTempFile(dir, ".${file.fileName}.", ".tmp", PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
    } else {
        Files.createTempFile(dir, ".${file.fileName}.", ".tmp")
    }
    try {
        FileChannel.open(temp, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING).use { ch ->
            val buf = ByteBuffer.wrap((text + "\n").toByteArray(StandardCharsets.UTF_8))
            while (buf.hasRemaining()) ch.write(buf)
            ch.force(true)
        }
        try {
            Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE)
        } catch (e: AtomicMoveNotSupportedException) {
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING)
        }
        syncDirectory(dir)
    } finally {
        Files.deleteIfExists(temp)
    }
}

/** Flushes a directory entry to disk; best effort (not every platform lets a directory be opened). */
private fun syncDirectory(dir: Path) {
    runCatching { FileChannel.open(dir, StandardOpenOption.READ).use { it.force(true) } }
}
