package com.homecore.smarthome.automation

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class TriggerTest {
    private fun record(tag: String) = """
        actions:
          - action: test.record
            data: {tag: "$tag"}
    """.trimIndent()

    @Test
    fun stateTriggerFromTo() = runTest {
        val h = AutomationHarness(this)
        h.set("binary_sensor.door", "off")
        h.start()
        h.automation("""
            triggers:
              - trigger: state
                entity_id: binary_sensor.door
                from: "off"
                to: "on"
        """.trimIndent() + "\n" + record("{{ trigger.to_state.state }}-{{ trigger.from_state.state }}"))
        h.set("binary_sensor.door", "on")
        h.set("binary_sensor.door", "off")
        h.set("binary_sensor.door", "unavailable")
        h.set("binary_sensor.door", "on")
        assertEquals(listOf("on-off"), h.recorded())
        // Attribute-only changes do not fire a plain state trigger.
        h.set("binary_sensor.door", "off")
        h.set("binary_sensor.door", "on", buildJsonObject { put("x", 1) })
        h.set("binary_sensor.door", "on", buildJsonObject { put("x", 2) })
        assertEquals(listOf("on-off", "on-off"), h.recorded())
    }

    @Test
    fun stateTriggerWithForUsesVirtualTimeAndCancels() = runTest {
        val h = AutomationHarness(this)
        h.set("light.hall", "off")
        h.start()
        h.automation("""
            triggers:
              - trigger: state
                entity_id: light.hall
                to: "on"
                for: {minutes: 5}
        """.trimIndent() + "\n" + record("{{ trigger.for.total_seconds() | int }}"))
        h.set("light.hall", "on")
        h.advance(4.minutes)
        h.set("light.hall", "off") // leaves "on" before 5 minutes: cancelled
        h.advance(10.minutes)
        assertEquals(emptyList(), h.recorded())
        h.set("light.hall", "on")
        h.advance(4.minutes + 59.seconds)
        assertEquals(emptyList(), h.recorded())
        h.advance(1.seconds)
        assertEquals(listOf("300"), h.recorded())
    }

    @Test
    fun attributeAndNotToTriggers() = runTest {
        val h = AutomationHarness(this)
        h.set("climate.ac", "cool", buildJsonObject { put("temperature", 20) })
        h.start()
        h.automation("""
            triggers:
              - trigger: state
                entity_id: climate.ac
                attribute: temperature
                id: attr
              - trigger: state
                entity_id: climate.ac
                not_to: [unavailable, unknown]
                id: avail
        """.trimIndent() + "\n" + record("{{ trigger.id }}"))
        h.set("climate.ac", "cool", buildJsonObject { put("temperature", 22) })
        h.set("climate.ac", "unavailable", buildJsonObject { put("temperature", 22) })
        h.set("climate.ac", "heat", buildJsonObject { put("temperature", 22) })
        assertEquals(listOf("attr", "avail"), h.recorded())
    }

    @Test
    fun numericStateFiresOnCrossingOnly() = runTest {
        val h = AutomationHarness(this)
        h.set("sensor.temp", "25")
        h.set("input_number.limit", "28")
        h.start()
        h.automation("""
            mode: parallel
            triggers:
              - trigger: numeric_state
                entity_id: sensor.temp
                above: input_number.limit
                below: 40
        """.trimIndent() + "\n" + record("{{ trigger.to_state.state }}"))
        h.set("sensor.temp", "29")
        h.set("sensor.temp", "30")
        h.set("sensor.temp", "41")
        h.set("sensor.temp", "35")
        h.set("sensor.temp", "not a number")
        h.set("sensor.temp", "31")
        assertEquals(listOf("29", "35", "31"), h.recorded())
    }

    @Test
    fun numericStateWithForAndValueTemplate() = runTest {
        val h = AutomationHarness(this)
        h.set("light.l", "on", buildJsonObject { put("brightness", 50) })
        h.start()
        h.automation("""
            triggers:
              - trigger: numeric_state
                entity_id: light.l
                value_template: "{{ state.attributes.brightness / 255 * 100 }}"
                above: 50
                for: "00:00:30"
        """.trimIndent() + "\n" + record("bright"))
        h.set("light.l", "on", buildJsonObject { put("brightness", 200) })
        h.advance(20.seconds)
        h.set("light.l", "on", buildJsonObject { put("brightness", 10) })
        h.advance(1.minutes)
        assertEquals(emptyList(), h.recorded())
        h.set("light.l", "on", buildJsonObject { put("brightness", 255) })
        h.advance(30.seconds)
        assertEquals(listOf("bright"), h.recorded())
    }

    @Test
    fun timeAndTimePatternTriggers() = runTest {
        val h = AutomationHarness(this)
        h.start()
        h.automation("""
            triggers:
              - trigger: time
                at: "10:30:00"
        """.trimIndent() + "\n" + record("at {{ trigger.now.strftime('%H:%M') }}"), id = "t1")
        h.automation("""
            mode: parallel
            triggers:
              - trigger: time_pattern
                minutes: "/20"
        """.trimIndent() + "\n" + record("pattern {{ trigger.now.strftime('%H:%M:%S') }}"), id = "t2")
        h.advance(1.hours)
        assertEquals(listOf("pattern 10:20:00", "at 10:30", "pattern 10:40:00", "pattern 11:00:00"), h.recorded())
        h.advance(24.hours)
        assertEquals(2, h.recorded().count { it == "at 10:30" }, "fires again the next day")
    }

    @Test
    fun timeTriggerFromInputDatetime() = runTest {
        val h = AutomationHarness(this)
        h.start()
        h.system.helpers.create("input_datetime", json("name" to "Wake", "has_time" to true, "initial" to "10:05:00"))
        testScheduler.runCurrent()
        h.automation("""
            triggers:
              - trigger: time
                at: input_datetime.wake
        """.trimIndent() + "\n" + record("wake"))
        h.advance(4.minutes)
        assertEquals(emptyList(), h.recorded())
        h.advance(1.minutes)
        assertEquals(listOf("wake"), h.recorded())
    }

    @Test
    fun sunTriggerWithOffset() = runTest {
        val h = AutomationHarness(this)
        h.start()
        h.automation("""
            triggers:
              - trigger: sun
                event: sunset
                offset: "-00:30:00"
        """.trimIndent() + "\n" + record("{{ now().strftime('%H:%M') }}"))
        h.advance(12.hours)
        // Amsterdam, 20 Dec: sunset about 15:29 UTC; minus 30 minutes.
        val fired = h.recorded().single()
        val minutes = fired.split(':').let { it[0].toInt() * 60 + it[1].toInt() }
        assertTrue(minutes in (14 * 60 + 55)..(15 * 60 + 5), "fired at $fired")
        assertTrue(h.state("sun.sun") in setOf("above_horizon", "below_horizon"))
    }

    @Test
    fun eventLifecycleAndTemplateTriggers() = runTest {
        val h = AutomationHarness(this)
        h.set("sensor.power", "10")
        h.automation("""
            mode: queued
            triggers:
              - trigger: homeassistant
                event: start
                id: start
              - trigger: event
                event_type: doorbell
                event_data: {button: front}
                id: bell
              - trigger: template
                value_template: "{{ states('sensor.power') | float > 100 }}"
                id: tmpl
        """.trimIndent() + "\n" + record("{{ trigger.id }}"))
        h.start()
        h.runtime.bus.fire("doorbell", buildJsonObject { put("button", "back") })
        h.runtime.bus.fire("doorbell", buildJsonObject { put("button", "front"); put("extra", 1) })
        testScheduler.runCurrent()
        h.set("sensor.power", "150")
        h.set("sensor.power", "160")
        h.set("sensor.power", "50")
        h.set("sensor.power", "500")
        assertEquals(listOf("start", "bell", "tmpl", "tmpl"), h.recorded())
    }

    @Test
    fun webhookAndDeviceTriggers() = runTest {
        val h = AutomationHarness(this)
        h.set("switch.plug", "off")
        h.start()
        h.automation("""
            mode: parallel
            triggers:
              - trigger: webhook
                webhook_id: secret-hook
                allowed_methods: [POST]
                id: hook
              - trigger: device
                domain: switch
                entity_id: switch.plug
                type: turned_on
                id: device
        """.trimIndent() + "\n" + record("{{ trigger.id }}{{ trigger.json.value if trigger.json is defined else '' }}"))
        assertTrue(h.system.webhooks.handle("secret-hook", com.homecore.smarthome.automation.WebhookRegistry.Request("POST", kotlinx.serialization.json.Json.parseToJsonElement("""{"value":7}"""))))
        assertTrue(!h.system.webhooks.handle("secret-hook", WebhookRegistry.Request("GET")))
        assertTrue(!h.system.webhooks.handle("other", WebhookRegistry.Request("POST")))
        testScheduler.runCurrent()
        h.set("switch.plug", "on")
        assertEquals(listOf("hook7", "device"), h.recorded())
    }

    @Test
    fun disabledAutomationDoesNotFire() = runTest {
        val h = AutomationHarness(this)
        h.set("switch.a", "off")
        h.start()
        h.automation("""
            triggers: [{trigger: state, entity_id: switch.a}]
        """.trimIndent() + "\n" + record("x"))
        h.runtime.services.call("automation", "turn_off", buildJsonObject { put("entity_id", "automation.a1") }).getOrThrow()
        testScheduler.runCurrent()
        assertEquals("off", h.state("automation.a1"))
        h.set("switch.a", "on")
        assertEquals(emptyList(), h.recorded())
        h.runtime.services.call("automation", "turn_on", buildJsonObject { put("entity_id", "automation.a1") }).getOrThrow()
        h.set("switch.a", "off")
        assertEquals(listOf("x"), h.recorded())
        assertTrue(h.attr("automation.a1", "last_triggered") != null)
        assertEquals("a1", (h.runtime.states["automation.a1"]!!.attributes["id"] as JsonPrimitive).content)
    }
}
