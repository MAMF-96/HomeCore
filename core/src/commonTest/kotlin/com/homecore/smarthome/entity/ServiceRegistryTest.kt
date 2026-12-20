package com.homecore.smarthome.entity

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.add
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ServiceRegistryTest {
    private val rt = EntityRuntime(time = FakeTime())
    private val calls = mutableListOf<ServiceCall>()

    private fun setup() {
        rt.registries.ensureArea("kitchen", "Kitchen")
        rt.registries.ensureArea("bedroom", "Bedroom")
        rt.registries.upsertDevice(DeviceEntry(id = "dev1", name = "Lamp", areaId = "kitchen"))
        rt.registries.upsertDevice(DeviceEntry(id = "dev2", name = "Strip", areaId = "kitchen"))
        rt.registries.getOrCreateEntity("light", "p", "u1", "lamp") { it.copy(deviceId = "dev1") }
        rt.registries.getOrCreateEntity("sensor", "p", "u1t", "lamp temperature") { it.copy(deviceId = "dev1") }
        // Entity area overrides its device's area.
        rt.registries.getOrCreateEntity("light", "p", "u2", "strip") { it.copy(deviceId = "dev2", areaId = "bedroom") }
        listOf("light.lamp", "sensor.lamp_temperature", "light.strip", "light.orphan").forEach { rt.states.set(it, "off") }
        rt.services.register("light", "turn_on") { calls += it }
    }

    @Test
    fun resolvesEntityDeviceAndAreaTargetsWithinTheDomain() = runTest {
        setup()
        rt.services.call("light", "turn_on", target = ServiceTarget(deviceIds = setOf("dev1"))).getOrThrow()
        assertEquals(listOf("light.lamp"), calls.last().entityIds, "device target: only the light, not the sensor")

        rt.services.call("light", "turn_on", target = ServiceTarget(areaIds = setOf("kitchen"))).getOrThrow()
        assertEquals(listOf("light.lamp"), calls.last().entityIds, "strip is overridden to bedroom")

        rt.services.call("light", "turn_on", target = ServiceTarget(areaIds = setOf("bedroom"))).getOrThrow()
        assertEquals(listOf("light.strip"), calls.last().entityIds)

        rt.services.call("light", "turn_on", target = ServiceTarget.entities("light.orphan", "light.missing")).getOrThrow()
        assertEquals(listOf("light.orphan"), calls.last().entityIds, "unknown entities are dropped")
    }

    @Test
    fun targetKeysInDataAreMergedAndStripped() = runTest {
        setup()
        val data = buildJsonObject {
            putJsonArray("entity_id") { add("light.lamp"); add("light.strip") }
            put("brightness", 128)
        }
        rt.services.call("light", "turn_on", data).getOrThrow()
        assertEquals(listOf("light.lamp", "light.strip"), calls.last().entityIds)
        assertEquals(setOf("brightness"), calls.last().data.keys)
        assertEquals(setOf("turn_on"), rt.services.services.value["light"])
    }

    @Test
    fun failuresAndEvents() = runTest {
        setup()
        val events = mutableListOf<Event>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { rt.bus.subscribe(EventTypes.CALL_SERVICE).toList(events) }
        assertIs<ServiceNotFoundException>(rt.services.call("light", "explode").exceptionOrNull())

        rt.services.register("switch", "turn_on") { error("relay stuck") }
        assertEquals("relay stuck", rt.services.call("switch", "turn_on").exceptionOrNull()?.message)
        assertEquals("switch", events.single().data["domain"]?.jsonPrimitive?.content)

        rt.services.unregister("switch", "turn_on")
        assertTrue(!rt.services.has("switch", "turn_on") && "switch" !in rt.services.services.value)
    }
}
