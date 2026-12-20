package com.homecore.smarthome.entity

import com.homecore.smarthome.storage.InMemoryKeyValueStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RegistriesTest {
    @Test
    fun entityIdsAreStableUniqueAndPersisted() {
        val store = InMemoryKeyValueStore()
        val r = Registries(store)
        val a = r.getOrCreateEntity("light", "mqtt1", "dev#main", "Kitchen Light")
        val b = r.getOrCreateEntity("light", "mqtt1", "dev2#main", "Kitchen Light")
        val again = r.getOrCreateEntity("light", "mqtt1", "dev#main", "Renamed")
        assertEquals("light.kitchen_light", a.entityId)
        assertEquals("light.kitchen_light_2", b.entityId)
        assertEquals(a.entityId, again.entityId, "same unique id keeps its entity id")
        assertEquals("sensor.abc_1", r.getOrCreateEntity("sensor", "p", "ABC#1", "مستشعر").entityId, "non-latin names fall back to the unique id")

        r.ensureArea("kitchen", "Kitchen")
        r.upsertDevice(DeviceEntry(id = "dev", name = "Lamp", areaId = "kitchen"))
        r.updateEntity(a.entityId) { it.copy(deviceId = "dev") }

        val reloaded = Registries(store)
        assertEquals(r.entities.value, reloaded.entities.value)
        assertEquals(r.devices.value, reloaded.devices.value)
        assertEquals(r.areas.value, reloaded.areas.value)
        assertEquals("kitchen", reloaded.areaOf(a.entityId))
        assertEquals(listOf("light.kitchen_light", "light.kitchen_light_2", "sensor.abc_1"), reloaded.entities.value.keys.toList())
    }

    @Test
    fun ensureAreaDoesNotRenameAndRemoveAreaUnassigns() {
        val r = Registries()
        r.upsertArea(Area("kitchen", "Cuisine"))
        assertEquals("Cuisine", r.ensureArea("kitchen", "Kitchen").name)
        r.upsertDevice(DeviceEntry(id = "d", name = "D", areaId = "kitchen"))
        r.removeArea("kitchen")
        assertNull(r.device("d")?.areaId)
        assertTrue(r.areas.value.isEmpty())
    }

    @Test
    fun corruptStoreStartsEmpty() {
        val r = Registries(InMemoryKeyValueStore(mapOf(Registries.KEY_ENTITIES to "{not json")))
        assertTrue(r.entities.value.isEmpty())
    }

    @Test
    fun slugs() {
        assertEquals("kitchen_ceiling_light_2", slugify("Kitchen Ceiling-Light 2"))
        assertEquals("", slugify("غرفة"))
    }

    @Test
    fun corruptOrNewerDocumentsAreKeptAside() {
        val garbage = InMemoryKeyValueStore(mapOf(Registries.KEY_DEVICES to "{not json"))
        val warnings = mutableListOf<String>()
        val r = Registries(garbage) { warnings += it }
        assertTrue(r.devices.value.isEmpty())
        assertEquals("{not json", garbage.read("${Registries.KEY_DEVICES}.corrupt"))
        assertEquals(1, warnings.size)

        val newer = """{"version":99,"items":[{"id":"x","name":"X"}]}"""
        val store = InMemoryKeyValueStore(mapOf(Registries.KEY_DEVICES to newer))
        val r2 = Registries(store)
        assertTrue(r2.devices.value.isEmpty())
        r2.upsertDevice(DeviceEntry(id = "y", name = "Y"))
        assertEquals(newer, store.read("${Registries.KEY_DEVICES}.corrupt"))
    }

    @Test
    fun removeIntegrationPurgesItsDevicesAndEntities() {
        val r = Registries()
        r.upsertDevice(DeviceEntry(id = "a:1", name = "A", integrationId = "a"))
        r.upsertDevice(DeviceEntry(id = "b:1", name = "B", integrationId = "b"))
        r.getOrCreateEntity("light", "a", "a:1#main", "A")
        r.getOrCreateEntity("light", "b", "b:1#main", "B")
        r.removeIntegration("a")
        assertEquals(listOf("b:1"), r.devices.value.keys.toList())
        assertEquals(listOf("light.b"), r.entities.value.keys.toList())
    }
}
