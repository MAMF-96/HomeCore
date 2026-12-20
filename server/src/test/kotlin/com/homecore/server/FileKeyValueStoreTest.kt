package com.homecore.server

import com.homecore.server.storage.FileKeyValueStore
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class FileKeyValueStoreTest {
    @Test
    fun roundTripsAndRejectsInvalidKeys() {
        val dir = Files.createTempDirectory("hc-store").resolve("data")
        val store = FileKeyValueStore(dir)
        assertNull(store.read("a"))
        store.write("server.tokens", "{}")
        assertEquals("{}", store.read("server.tokens"))
        listOf("", "../x", "a/b", ".hidden", "a b").forEach { key ->
            assertFailsWith<IllegalArgumentException>(key) { store.write(key, "x") }
        }
    }

    @Test
    fun usesOwnerOnlyPermissions() {
        val dir = Files.createTempDirectory("hc-perm").resolve("data")
        if (!dir.fileSystem.supportedFileAttributeViews().contains("posix")) return
        val store = FileKeyValueStore(dir)
        store.write("k", "v")
        store.write("k", "v2")
        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(dir)))
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(dir.resolve("k.json"))))
    }
}
