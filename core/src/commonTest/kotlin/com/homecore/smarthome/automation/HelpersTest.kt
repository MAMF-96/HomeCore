package com.homecore.smarthome.automation

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class HelpersTest {
    private suspend fun AutomationHarness.call(domain: String, service: String, entity: String, data: JsonObject = JsonObject(emptyMap())) =
        runtime.services.call(domain, service, JsonObject(data + ("entity_id" to JsonPrimitive(entity)))).also { test.testScheduler.runCurrent() }

    private suspend fun AutomationHarness.create(type: String, data: JsonObject): JsonObject =
        system.helpers.create(type, data).also { test.testScheduler.runCurrent() }

    @Test
    fun inputBooleanNumberSelectTextDatetimeButton() = runTest {
        val h = AutomationHarness(this); h.start()
        h.create("input_boolean", json("name" to "Guest mode"))
        h.call("input_boolean", "toggle", "input_boolean.guest_mode").getOrThrow()
        assertEquals("on", h.state("input_boolean.guest_mode"))

        h.create("input_number", json("name" to "Target", "min" to 10, "max" to 30, "step" to 0.5, "initial" to 20))
        h.call("input_number", "increment", "input_number.target")
        assertEquals("20.5", h.state("input_number.target"))
        assertTrue(h.call("input_number", "set_value", "input_number.target", json("value" to 99)).isFailure)
        h.call("input_number", "set_value", "input_number.target", json("value" to 12)).getOrThrow()
        assertEquals("12.0", h.state("input_number.target"))

        h.create("input_select", buildJsonObject { put("name", "Mode"); putJsonArray("options") { add(JsonPrimitive("home")); add(JsonPrimitive("away")); add(JsonPrimitive("night")) } })
        h.call("input_select", "select_next", "input_select.mode")
        assertEquals("away", h.state("input_select.mode"))
        h.call("input_select", "select_previous", "input_select.mode")
        h.call("input_select", "select_previous", "input_select.mode")
        assertEquals("night", h.state("input_select.mode"), "cycles")
        assertTrue(h.call("input_select", "select_option", "input_select.mode", json("option" to "nope")).isFailure)

        h.create("input_text", json("name" to "Code", "max" to 4, "pattern" to "[0-9]*"))
        h.call("input_text", "set_value", "input_text.code", json("value" to "1234")).getOrThrow()
        assertTrue(h.call("input_text", "set_value", "input_text.code", json("value" to "12a")).isFailure)
        assertEquals("1234", h.state("input_text.code"))

        h.create("input_datetime", json("name" to "Alarm", "has_date" to true, "has_time" to true))
        h.call("input_datetime", "set_datetime", "input_datetime.alarm", json("datetime" to "2026-12-24 07:30:00")).getOrThrow()
        assertEquals("2026-12-24 07:30:00", h.state("input_datetime.alarm"))
        assertEquals("7", h.attr("input_datetime.alarm", "hour"))

        h.create("input_button", json("name" to "Doorbell"))
        h.call("input_button", "press", "input_button.doorbell").getOrThrow()
        assertTrue(h.state("input_button.doorbell")!!.startsWith("2026-12-20T10:00"))

        assertFailsWith<ConfigException> { h.create("input_number", json("name" to "Bad", "min" to 5, "max" to 1)) }
        assertFailsWith<ConfigException> { h.create("nope", json("name" to "x")) }
    }

    @Test
    fun counterAndCrudAndRestore() = runTest {
        val h = AutomationHarness(this); h.start()
        val item = h.create("counter", json("name" to "Visitors", "maximum" to 2))
        assertEquals("visitors", (item["id"] as JsonPrimitive).content)
        repeat(3) { h.call("counter", "increment", "counter.visitors") }
        assertEquals("2", h.state("counter.visitors"), "capped at maximum")
        h.system.helpers.update("counter", "visitors", json("step" to 2, "maximum" to 10))
        testScheduler.runCurrent()
        h.call("counter", "increment", "counter.visitors")
        assertEquals("4", h.state("counter.visitors"), "restored value kept, new step")
        h.advance(5.seconds) // debounced save
        h.system.stop()
        val h2 = AutomationHarness(this, h.store); h2.start()
        assertEquals("4", h2.state("counter.visitors"))
        assertEquals(1, h2.system.helpers.list("counter").size)
        h2.system.helpers.delete("counter", "visitors")
        testScheduler.runCurrent()
        assertEquals(null, h2.state("counter.visitors"))
    }

    @Test
    fun timerLifecycleAndEvents() = runTest {
        val h = AutomationHarness(this); h.start()
        h.create("timer", json("name" to "Tea", "duration" to "00:03:00"))
        h.automation("""
            mode: queued
            triggers: [{trigger: event, event_type: timer.finished, event_data: {entity_id: timer.tea}}]
            actions: [{action: test.record, data: {tag: finished}}]
        """.trimIndent())
        h.call("timer", "start", "timer.tea").getOrThrow()
        assertEquals("active", h.state("timer.tea"))
        h.advance(1.minutes)
        h.call("timer", "pause", "timer.tea")
        assertEquals("paused", h.state("timer.tea"))
        assertEquals("0:02:00", h.attr("timer.tea", "remaining"))
        h.advance(10.minutes)
        h.call("timer", "start", "timer.tea")
        h.advance(2.minutes)
        assertEquals("idle", h.state("timer.tea"))
        assertEquals(listOf("finished"), h.recorded())
        h.call("timer", "start", "timer.tea", json("duration" to 10))
        h.call("timer", "cancel", "timer.tea")
        h.advance(1.minutes)
        assertEquals(listOf("finished"), h.recorded())
    }

    @Test
    fun scheduleFollowsItsBlocks() = runTest {
        val h = AutomationHarness(this); h.start()
        h.create("schedule", buildJsonObject {
            put("name", "Heating")
            putJsonArray("sunday") { add(buildJsonObject { put("from", "10:30:00"); put("to", "11:00:00") }) }
        })
        assertEquals("off", h.state("schedule.heating"))
        h.advance(30.minutes)
        assertEquals("on", h.state("schedule.heating"))
        h.advance(30.minutes)
        assertEquals("off", h.state("schedule.heating"))
        assertFailsWith<ConfigException> {
            h.create("schedule", buildJsonObject { put("name", "Bad"); putJsonArray("monday") { add(buildJsonObject { put("from", "10:00"); put("to", "09:00") }) } })
        }
    }

    @Test
    fun templateSensorsAndBinarySensors() = runTest {
        val h = AutomationHarness(this)
        h.set("sensor.a", "2"); h.set("sensor.b", "3")
        h.start()
        h.create("template", json("name" to "Sum", "state" to "{{ states('sensor.a') | int + states('sensor.b') | int }}", "unit_of_measurement" to "W"))
        h.create("template", json("name" to "Busy", "template_type" to "binary_sensor", "state" to "{{ states('sensor.sum') | int > 10 }}"))
        assertEquals("5", h.state("sensor.sum"))
        assertEquals("W", h.attr("sensor.sum", "unit_of_measurement"))
        assertEquals("off", h.state("binary_sensor.busy"))
        h.set("sensor.b", "30")
        assertEquals("32", h.state("sensor.sum"))
        assertEquals("on", h.state("binary_sensor.busy"))
        assertFailsWith<ConfigException> { h.create("template", json("name" to "Broken", "state" to "{{ 1 + }}")) }
    }

    @Test
    fun utilityMeterDerivativeMinMaxThreshold() = runTest {
        val h = AutomationHarness(this)
        val kwh = buildJsonObject { put("unit_of_measurement", "kWh") }
        h.set("sensor.energy", "100", kwh)
        h.set("sensor.t1", "20"); h.set("sensor.t2", "24")
        h.start()
        h.create("utility_meter", json("name" to "Daily energy", "source" to "sensor.energy", "cycle" to "daily"))
        h.create("derivative", json("name" to "Energy rate", "source" to "sensor.energy", "unit_time" to "h"))
        h.create("min_max", buildJsonObject { put("name", "Avg temp"); put("type", "mean"); putJsonArray("entity_ids") { add(JsonPrimitive("sensor.t1")); add(JsonPrimitive("sensor.t2")) } })
        h.create("threshold", json("name" to "Hot", "entity_id" to "sensor.t1", "upper" to 25, "hysteresis" to 1))

        h.advance(1.hours)
        h.set("sensor.energy", "101.5", kwh)
        assertEquals("1.5", h.state("sensor.daily_energy"))
        assertEquals("kWh", h.attr("sensor.daily_energy", "unit_of_measurement"))
        assertEquals("1.5", h.state("sensor.energy_rate"))
        h.set("sensor.energy", "102", kwh)
        assertEquals("2.0", h.state("sensor.daily_energy"))
        h.runtime.services.call("utility_meter", "calibrate", buildJsonObject { put("entity_id", "sensor.daily_energy"); put("value", 10) }).getOrThrow()
        assertEquals("10.0", h.state("sensor.daily_energy"))
        h.advance(14.hours) // past midnight: reset
        assertEquals("0.0", h.state("sensor.daily_energy"))
        assertEquals("10.0", h.attr("sensor.daily_energy", "last_period"))

        assertEquals("22.0", h.state("sensor.avg_temp"))
        h.set("sensor.t2", "30")
        assertEquals("25.0", h.state("sensor.avg_temp"))

        assertEquals("off", h.state("binary_sensor.hot"))
        h.set("sensor.t1", "25.5")
        assertEquals("off", h.state("binary_sensor.hot"), "within hysteresis")
        h.set("sensor.t1", "26.5")
        assertEquals("on", h.state("binary_sensor.hot"))
        h.set("sensor.t1", "24.5")
        assertEquals("on", h.state("binary_sensor.hot"), "within hysteresis")
        h.set("sensor.t1", "23")
        assertEquals("off", h.state("binary_sensor.hot"))
        assertEquals("below", h.attr("binary_sensor.hot", "position"))
    }

    @Test
    fun helperIdsAreUniqueAcrossTypes() = runTest {
        val h = AutomationHarness(this); h.start()
        h.create("input_boolean", json("name" to "Kitchen"))
        val second = h.create("counter", json("name" to "Kitchen"))
        assertEquals("kitchen_2", (second["id"] as JsonPrimitive).content)
        assertEquals(JsonArray(emptyList()), JsonArray(h.system.helpers.list("timer")))
        @Suppress("UNUSED_VARIABLE") val unused = buildJsonObject { putJsonObject("x") {} }
    }
}
