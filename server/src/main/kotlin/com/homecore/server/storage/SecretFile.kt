package com.homecore.server.storage

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

/** Writes [text] to [file], replacing it, with `0600` permissions where POSIX is available. */
fun writeSecretFile(file: Path, text: String) {
    Files.deleteIfExists(file)
    if (file.fileSystem.supportedFileAttributeViews().contains("posix")) {
        Files.createFile(file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
    }
    Files.writeString(file, text + "\n", StandardCharsets.UTF_8)
}
