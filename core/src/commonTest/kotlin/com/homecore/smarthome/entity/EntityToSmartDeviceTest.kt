package com.homecore.smarthome.entity

import kotlin.test.Test
import kotlin.test.assertEquals

class EntityToSmartDeviceTest {
    @Test
    fun orderFollowsDeviceRegistryNotStateInsertion() {
        val devices = linkedMapOf("d1" to DeviceEntry(id = "d1", name = "One"), "d2" to DeviceEntry(id = "d2", name = "Two"))
        val entities = mapOf(
            "switch.one" to EntityEntry("switch.one", "d1#main", "p", deviceId = "d1", translationKey = LegacyKeys.MAIN),
            "switch.two" to EntityEntry("switch.two", "d2#main", "p", deviceId = "d2", translationKey = LegacyKeys.MAIN),
        )
        val t = kotlinx.datetime.Instant.parse("2026-01-01T00:00:00Z")
        fun st(id: String) = EntityState(id, "on", lastChanged = t, lastUpdated = t)
        // d2's state was (re)added first, as after a reconnect.
        val states = linkedMapOf("switch.two" to st("switch.two"), "switch.one" to st("switch.one"))
        assertEquals(listOf("d1", "d2"), EntityToSmartDevice.project(states, entities, devices).map { it.id })
    }
}
