package com.homecore.smarthome.automation

import com.homecore.smarthome.entity.LegacyKeys
import com.homecore.smarthome.model.AutomationAction
import com.homecore.smarthome.model.AutomationCondition
import com.homecore.smarthome.model.AutomationRule
import com.homecore.smarthome.model.AutomationTrigger
import com.homecore.smarthome.model.DeviceCommand
import com.homecore.smarthome.model.DeviceType
import com.homecore.smarthome.model.Metric
import com.homecore.smarthome.model.RoomId
import com.homecore.smarthome.model.SmartDevice
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class LegacyAutomationMigrationTest {
    private val lamp = SmartDevice("mqtt1:lamp", "Lamp", "Lamp", RoomId.BEDROOM, DeviceType.LIGHT)
    private val entities = mapOf(
        "mqtt1:plug" to mapOf(LegacyKeys.MAIN to "switch.plug", LegacyKeys.POWER to "sensor.plug_power"),
        "mqtt1:lamp" to mapOf(LegacyKeys.MAIN to "light.lamp"),
        "mqtt1:ac" to mapOf(LegacyKeys.MAIN to "climate.ac"),
    )
    private val migration = LegacyAutomationMigration(
        entityOf = { d, k -> entities[d]?.get(k) },
        deviceOf = { if (it == lamp.id) lamp else null },
        sceneEntityOf = { if (it == "s1") "scene.movie" else null },
    )

    @Test
    fun convertedRuleIsValidAndRuns() = runTest {
        val h = AutomationHarness(this)
        h.set("switch.plug", "off"); h.set("light.lamp", "off"); h.set("sensor.plug_power", "5")
        val commands = mutableListOf<DeviceCommand>()
        h.runtime.services.register("homecore", "device_command") { commands += LegacyAutomationMigration.decodeCommand(it.data) }
        h.start()
        val rule = AutomationRule(
            id = "r1", name = "Plug on → lamp",
            triggers = listOf(AutomationTrigger.State("mqtt1:plug", on = true), AutomationTrigger.NumericState("mqtt1:plug", Metric.POWER, above = 100.0)),
            conditions = listOf(AutomationCondition.TimeWindow("09:00", "10:00")),
            actions = listOf(
                AutomationAction.Device(DeviceCommand(lamp.id, isOn = true, brightness = 40)),
                AutomationAction.Delay(1),
                AutomationAction.Device(DeviceCommand("mqtt9:gone", isOn = false)),
                AutomationAction.Notify("Plug is on"),
            ),
        )
        val raw = migration.convert(rule)
        assertEquals("legacy_r1", (raw["id"] as JsonPrimitive).content)
        ConfigParser.automation(raw) // valid HA config
        h.system.automations.setExternal(LegacyAutomationMigration.SOURCE, listOf(raw))
        testScheduler.runCurrent()
        assertEquals(LegacyAutomationMigration.SOURCE, h.system.automations.sourceOf("legacy_r1"))

        h.set("switch.plug", "on") // 10:00:00 is inside the inclusive 09:00-10:00 window
        h.advance(2.seconds)
        assertEquals("on", h.state("light.lamp"))
        assertEquals("40", h.calls.first { it.domain == "light" }.data["brightness_pct"]?.let { (it as JsonPrimitive).content })
        assertEquals(listOf(DeviceCommand("mqtt9:gone", isOn = false)), commands)
        assertEquals(listOf("Plug is on"), h.notifications)

        h.advance(60.seconds) // now 10:01: outside the window
        h.set("switch.plug", "off"); h.set("switch.plug", "on")
        h.advance(2.seconds)
        assertEquals(1, commands.size)
    }

    @Test
    fun metricsAndStatesMapToEntities() {
        val climateOn = migration.convert(AutomationRule("c", "AC", listOf(AutomationTrigger.State("mqtt1:ac", on = true)),
            listOf(AutomationCondition.NumericState("mqtt1:ac", Metric.TEMPERATURE, above = 25.0)),
            listOf(AutomationAction.Scene("s1"), AutomationAction.Scene("unknown"))))
        val cfg = ConfigParser.automation(climateOn)
        val t = cfg.triggers.single() as TriggerConfig.State
        assertEquals(listOf("climate.ac"), t.entityIds)
        assertTrue(climateOn.toString().contains("current_temperature"))
        assertTrue(climateOn.toString().contains("scene.movie"))
        assertTrue(climateOn.toString().contains("homecore.run_scene"))
        val brightness = migration.convert(AutomationRule("b", "B", listOf(AutomationTrigger.NumericState(lamp.id, Metric.BRIGHTNESS, below = 10.0)), actions = emptyList()))
        ConfigParser.automation(brightness)
        val unresolved = migration.convert(AutomationRule("u", "U", listOf(AutomationTrigger.State("x:y", on = false)), actions = emptyList()))
        assertTrue(unresolved.toString().contains("sensor.unresolved_x_y"))
        assertEquals("07:05:59", LegacyAutomationMigration.hhmmss("7:5", 59))
    }
}
