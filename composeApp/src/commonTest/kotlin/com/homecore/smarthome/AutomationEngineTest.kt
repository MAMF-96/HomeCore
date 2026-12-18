package com.homecore.smarthome

import com.homecore.smarthome.automation.AutomationEngine
import com.homecore.smarthome.debug.DebugLogger
import com.homecore.smarthome.model.AutomationAction
import com.homecore.smarthome.model.AutomationCondition
import com.homecore.smarthome.model.AutomationRule
import com.homecore.smarthome.model.AutomationTrigger
import com.homecore.smarthome.model.DeviceCommand
import com.homecore.smarthome.model.Metric
import com.homecore.smarthome.model.SmartDevice
import com.homecore.smarthome.repository.SeedData
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AutomationEngineTest {
    private fun engine(scope: TestScope, devices: MutableStateFlow<List<SmartDevice>>, rules: List<AutomationRule>, sent: MutableList<DeviceCommand>, clock: Pair<Int, Int> = 12 to 0) =
        AutomationEngine(scope, DebugLogger(), devices, { rules }, { sent += it; Result.success(Unit) }, { Result.success(Unit) }, { _, _ -> }, {}, clock = { clock })

    private val hot = AutomationRule(
        "r", "hot", triggers = listOf(AutomationTrigger.NumericState("sensor_living", Metric.TEMPERATURE, above = 28.0)),
        conditions = listOf(AutomationCondition.State("ac_living", on = true)),
        actions = listOf(AutomationAction.Device(DeviceCommand("ac_living", targetTempC = 21))),
    )

    private fun withTemp(list: List<SmartDevice>, t: Double) = list.map { if (it.id == "sensor_living") it.copy(temperatureC = t) else it }

    @Test fun numericFiresOnlyWhenEnteringWindow() = runTest(StandardTestDispatcher()) {
        val devices = MutableStateFlow(withTemp(SeedData.devices, 27.0))
        val sent = mutableListOf<DeviceCommand>()
        val e = engine(this, devices, listOf(hot), sent)
        val prev = devices.value.associateBy { it.id }
        val now = withTemp(SeedData.devices, 29.0).associateBy { it.id }
        e.evaluateStateTriggers(prev, now); advanceUntilIdle()
        assertEquals(1, sent.size)
        e.evaluateStateTriggers(now, withTemp(SeedData.devices, 30.0).associateBy { it.id }); advanceUntilIdle()
        assertEquals(1, sent.size, "staying above threshold must not re-fire")
    }

    @Test fun conditionBlocks() = runTest(StandardTestDispatcher()) {
        val base = SeedData.devices.map { if (it.id == "ac_living") it.copy(isOn = false) else it }
        val devices = MutableStateFlow(base)
        val sent = mutableListOf<DeviceCommand>()
        val e = engine(this, devices, listOf(hot), sent)
        e.evaluateStateTriggers(withTemp(base, 27.0).associateBy { it.id }, withTemp(base, 29.0).associateBy { it.id }); advanceUntilIdle()
        assertTrue(sent.isEmpty())
    }

    @Test fun stateTriggerAndTimeWindowWrap() = runTest(StandardTestDispatcher()) {
        val rule = AutomationRule(
            "k", "kettle", triggers = listOf(AutomationTrigger.State("plug_kettle", on = true)),
            conditions = listOf(AutomationCondition.TimeWindow("22:00", "06:00")),
            actions = listOf(AutomationAction.Device(DeviceCommand("plug_kettle", isOn = false))),
        )
        val off = SeedData.devices
        val on = off.map { if (it.id == "plug_kettle") it.copy(isOn = true) else it }
        val sent = mutableListOf<DeviceCommand>()
        engine(this, MutableStateFlow(on), listOf(rule), sent, clock = 23 to 30)
            .evaluateStateTriggers(off.associateBy { it.id }, on.associateBy { it.id }); advanceUntilIdle()
        assertEquals(1, sent.size)
        val sent2 = mutableListOf<DeviceCommand>()
        engine(this, MutableStateFlow(on), listOf(rule), sent2, clock = 12 to 0)
            .evaluateStateTriggers(off.associateBy { it.id }, on.associateBy { it.id }); advanceUntilIdle()
        assertTrue(sent2.isEmpty())
    }
}
