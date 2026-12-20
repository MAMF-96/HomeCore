package com.homecore.smarthome.automation

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class ActionTest {
    private suspend fun AutomationHarness.run(actions: String, extra: String = "", vars: Map<String, Any?> = emptyMap()): RunTrace {
        automation("triggers: [{trigger: event, event_type: go}]\n$extra\nactions:\n" + actions.prependIndent("  "))
        system.automations.trigger("a1", vars)
        test.testScheduler.runCurrent()
        return traces().last()
    }

    @Test
    fun serviceCallsRenderTargetsAndData() = runTest {
        val h = AutomationHarness(this)
        h.set("light.kitchen", "off")
        h.start()
        val t = h.run("""
            - action: light.turn_on
              target: {entity_id: "{{ 'light.' ~ 'kitchen' }}"}
              data: {brightness: "{{ 100 + 28 }}"}
            - service: test.record
              data_template: {tag: legacy}
        """.trimIndent())
        assertEquals("on", h.state("light.kitchen"))
        val call = h.calls.first { it.domain == "light" }
        assertEquals(listOf("light.kitchen"), call.entityIds)
        assertEquals(JsonPrimitive(128), call.data["brightness"])
        assertEquals(listOf("legacy"), h.recorded())
        assertEquals(ScriptExecution.FINISHED, t.scriptExecution)
        val step = t.full()["trace"]!!.jsonObject["action/0"]!!.jsonArray[0].jsonObject
        assertEquals("light", step["result"]!!.jsonObject["params"]!!.jsonObject["domain"]!!.jsonPrimitive.content)
    }

    @Test
    fun delayAndWaitTemplateWithTimeout() = runTest {
        val h = AutomationHarness(this)
        h.set("binary_sensor.door", "open")
        h.start()
        h.run("""
            - delay: "00:00:10"
            - action: test.record
              data: {tag: after-delay}
            - wait_template: "{{ is_state('binary_sensor.door', 'closed') }}"
              timeout: {minutes: 1}
            - action: test.record
              data: {tag: "waited {{ wait.completed }}"}
            - wait_template: "{{ is_state('binary_sensor.door', 'locked') }}"
              timeout: 5
              continue_on_timeout: false
            - action: test.record
              data: {tag: never}
        """.trimIndent())
        assertEquals(emptyList(), h.recorded())
        h.advance(10.seconds)
        assertEquals(listOf("after-delay"), h.recorded())
        h.advance(30.seconds)
        h.set("binary_sensor.door", "closed")
        assertEquals(listOf("after-delay", "waited True"), h.recorded())
        h.advance(10.seconds)
        assertEquals(listOf("after-delay", "waited True"), h.recorded())
        assertEquals(ScriptExecution.ABORTED, h.traces().last().scriptExecution)
    }

    @Test
    fun waitForTrigger() = runTest {
        val h = AutomationHarness(this)
        h.set("switch.a", "off")
        h.start()
        h.run("""
            - wait_for_trigger:
                - trigger: state
                  entity_id: switch.a
                  to: "on"
              timeout: "00:01:00"
            - action: test.record
              data: {tag: "{{ wait.trigger.to_state.state if wait.trigger else 'timeout' }}"}
            - wait_for_trigger: [{trigger: event, event_type: never}]
              timeout: 3
            - action: test.record
              data: {tag: "{{ 'no trigger' if wait.trigger is none else 'set' }}"}
        """.trimIndent())
        h.advance(20.seconds)
        h.set("switch.a", "on")
        h.advance(3.seconds)
        assertEquals(listOf("on", "no trigger"), h.recorded())
    }

    @Test
    fun chooseAndIf() = runTest {
        val h = AutomationHarness(this)
        h.set("sensor.mode", "b")
        h.start()
        h.run("""
            - choose:
                - conditions: "{{ is_state('sensor.mode', 'a') }}"
                  sequence: [{action: test.record, data: {tag: A}}]
                - conditions:
                    - condition: state
                      entity_id: sensor.mode
                      state: b
                  sequence: [{action: test.record, data: {tag: B}}]
              default: [{action: test.record, data: {tag: default}}]
            - if: [{condition: template, value_template: "{{ false }}"}]
              then: [{action: test.record, data: {tag: then}}]
              else: [{action: test.record, data: {tag: else}}]
            - choose: []
              default: [{action: test.record, data: {tag: only-default}}]
        """.trimIndent())
        assertEquals(listOf("B", "else", "only-default"), h.recorded())
        val trace = h.traces().last().full()["trace"]!!.jsonObject
        assertEquals("1", trace["action/0"]!!.jsonArray[0].jsonObject["result"]!!.jsonObject["choice"]!!.jsonPrimitive.content)
        assertTrue("action/0/choose/1/sequence/0" in trace)
        assertTrue("action/1/else/0" in trace)
    }

    @Test
    fun repeatVariants() = runTest {
        val h = AutomationHarness(this)
        h.start()
        h.set("counter.c", "0")
        h.run("""
            - repeat:
                count: 3
                sequence: [{action: test.record, data: {tag: "c{{ repeat.index }}{{ '!' if repeat.last else '' }}"}}]
            - repeat:
                for_each: [x, y]
                sequence: [{action: test.record, data: {tag: "f{{ repeat.item }}"}}]
            - variables: {n: 0}
            - repeat:
                while: "{{ n < 2 }}"
                sequence:
                  - variables: {n: "{{ n + 1 }}"}
                  - action: test.record
                    data: {tag: "w{{ n }}"}
            - repeat:
                until: "{{ repeat.index >= 2 }}"
                sequence: [{action: test.record, data: {tag: "u{{ repeat.index }}"}}]
        """.trimIndent())
        assertEquals(listOf("c1", "c2", "c3!", "fx", "fy", "w1", "w2", "u1", "u2"), h.recorded())
    }

    @Test
    fun runawayRepeatIsStopped() = runTest {
        val h = AutomationHarness(this)
        h.start()
        val t = h.run("""
            - repeat:
                while: "{{ true }}"
                sequence: [{variables: {x: 1}}]
        """.trimIndent())
        assertEquals(ScriptExecution.ERROR, t.scriptExecution)
        assertTrue(t.error!!.contains("10000"))
    }

    @Test
    fun parallelSequenceVariablesStopEventScene() = runTest {
        val h = AutomationHarness(this)
        h.set("light.a", "off")
        h.set("light.b", "on")
        h.start()
        h.system.scenes.save("evening", json("name" to "Evening", "entities" to buildJsonObject { put("light.a", "on"); put("light.b", "off") }))
        testScheduler.runCurrent()
        val events = mutableListOf<String>()
        backgroundScope.launchCollect(h) { events += it }
        val t = h.run("""
            - parallel:
                - sequence:
                    - delay: 2
                    - action: test.record
                      data: {tag: slow}
                - action: test.record
                  data: {tag: fast}
            - variables: {greeting: "hi {{ who }}"}
            - sequence:
                - event: custom_event
                  event_data: {msg: "{{ greeting }}"}
            - scene: scene.evening
            - stop: done
            - action: test.record
              data: {tag: unreachable}
        """.trimIndent(), extra = "variables: {who: there}")
        h.advance(2.seconds)
        assertEquals(listOf("fast", "slow"), h.recorded())
        assertEquals(listOf("hi there"), events)
        assertEquals("on", h.state("light.a"))
        assertEquals("off", h.state("light.b"))
        assertEquals(ScriptExecution.FINISHED, t.scriptExecution)
    }

    @Test
    fun errorsStopTheRunUnlessContinueOnError() = runTest {
        val h = AutomationHarness(this)
        h.start()
        val t = h.run("""
            - action: test.fail
              continue_on_error: true
            - action: test.record
              data: {tag: continued}
            - action: test.fail
            - action: test.record
              data: {tag: never}
        """.trimIndent())
        assertEquals(listOf("continued"), h.recorded())
        assertEquals(ScriptExecution.ERROR, t.scriptExecution)
        assertNotNull(t.error)
        assertTrue(h.logs.any { it.level == AutomationLog.Level.ERROR })
    }

    @Test
    fun conditionsGateTheRunAndAreTraced() = runTest {
        val h = AutomationHarness(this)
        h.set("sensor.t", "15")
        h.set("light.x", "on")
        h.start()
        h.automation("""
            triggers: [{trigger: event, event_type: go, id: go}]
            conditions:
              - condition: numeric_state
                entity_id: sensor.t
                below: 20
              - or:
                  - condition: state
                    entity_id: light.x
                    state: "off"
                  - condition: trigger
                    id: go
              - not:
                  - condition: time
                    weekday: [mon, tue]
              - condition: time
                after: "09:00"
                before: "11:00"
              - condition: sun
                after: sunrise
                before: sunset
              - condition: state
                entity_id: light.x
                state: "on"
                for: {minutes: 1}
            actions: [{action: test.record, data: {tag: ran}}]
        """.trimIndent())
        h.runtime.bus.fire("go"); testScheduler.runCurrent()
        assertEquals(emptyList(), h.recorded(), "light.x has not been on for a minute yet")
        assertEquals(ScriptExecution.FAILED_CONDITIONS, h.traces().last().scriptExecution)
        h.advance(2.minutes)
        h.runtime.bus.fire("go"); testScheduler.runCurrent()
        assertEquals(listOf("ran"), h.recorded())
        h.set("sensor.t", "25")
        h.runtime.bus.fire("go"); testScheduler.runCurrent()
        assertEquals(listOf("ran"), h.recorded())
        h.set("sensor.t", "15")
        h.advance(2.hours) // 12:02: outside the 09:00-11:00 window
        h.runtime.bus.fire("go"); testScheduler.runCurrent()
        assertEquals(listOf("ran"), h.recorded())
        val tr = h.traces().last().full()["trace"]!!.jsonObject
        assertEquals("false", tr["condition/3"]!!.jsonArray[0].jsonObject["result"]!!.jsonObject["result"]!!.jsonPrimitive.content)
    }

    @Test
    fun timeConditionWrapsMidnightAndNightSunCondition() = runTest {
        val h = AutomationHarness(this)
        h.start()
        val c = ConditionChecker(h.system.env)
        fun check(yaml: String) = c.check(ConfigParser.condition(com.homecore.smarthome.yaml.Yaml.parse(yaml)), emptyMap())
        assertTrue(!check("{condition: time, after: '22:00', before: '06:00'}"))
        assertTrue(check("{condition: time, after: '09:59', before: '10:01'}"))
        assertTrue(!check("{condition: sun, after: sunset, before: sunrise}"), "10:00 in Amsterdam is day")
        h.advance(12.hours)
        assertTrue(check("{condition: time, after: '22:00', before: '06:00'}"))
        assertTrue(check("{condition: sun, after: sunset, before: sunrise}"))
        assertTrue(check("{and: [{condition: template, value_template: '{{ true }}'}, '{{ 1 == 1 }}']}"))
    }
}

private fun CoroutineScope.launchCollect(h: AutomationHarness, sink: (String) -> Unit) =
    launch(start = CoroutineStart.UNDISPATCHED) {
        h.runtime.bus.subscribe("custom_event").collect { sink((it.data["msg"] as JsonPrimitive).content) }
    }
