package com.homecore.smarthome.entity

import com.homecore.smarthome.storage.InMemoryKeyValueStore
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals

class RegistriesConcurrencyTest {
    @Test
    fun finalPersistedEqualsInMemoryAfterConcurrentUpdates() {
        repeat(20) {
            val store = InMemoryKeyValueStore()
            val r = Registries(store)
            val threads = (0 until 8).map { t ->
                thread { repeat(100) { i -> r.upsertDevice(DeviceEntry(id = "d$t-$i", name = "n$i")) } }
            }
            threads.forEach { it.join() }
            assertEquals(800, r.devices.value.size)
            assertEquals(r.devices.value, Registries(store).devices.value)
        }
    }

    @Test
    fun inMemoryStoreIsThreadSafe() {
        val store = InMemoryKeyValueStore()
        (0 until 8).map { t -> thread { repeat(200) { i -> store.write("k$t-$i", "v") } } }.forEach { it.join() }
        assertEquals(1600, store.snapshot().size)
    }
}
