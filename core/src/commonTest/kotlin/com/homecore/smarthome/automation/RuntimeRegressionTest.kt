package com.homecore.smarthome.automation

import com.homecore.smarthome.entity.Context
import com.homecore.smarthome.yaml.Yaml
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** Regression tests for the automation runtime: traces, run modes, persistence, reload, timers, legacy state. */
@OptIn(ExperimentalCoroutinesApi::class)
class RuntimeRegressionTest {

    @Test
    fun tracesKeepAtMostTheStepLimitAndSayTheyWereTruncated() {
        val trace = RunTrace("automation", "a1", "run1", Context(), JsonObject(emptyMap()), null, TEST_START)
        repeat(RunTrace.MAX_STEPS + 5) { trace.step("step/$it", TEST_START) }
        assertEquals(RunTrace.MAX_STEPS, trace.steps.size)
        assertTrue(trace.isTruncated)
        assertTrue(trace.full()["truncated"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun runsCancelledBeforeTheyStartAreFinishedAsCancelled() = runTest {
        val h = AutomationHarness(this)
        h.start()
        h.automation(
            """
            triggers: [{trigger: event, event_type: never}]
            mode: queued
            max: 5
            actions:
              - delay: "00:00:10"
              - service: test.record
                data: {tag: done}
            """.trimIndent(),
        )
        h.system.automations.trigger("a1")
        h.system.automations.trigger("a1") // waits in the queue behind the first run
        testScheduler.runCurrent()
        h.system.automations.setEnabled("a1", false, stopActions = true)
        testScheduler.runCurrent()
        val traces = h.traces()
        assertEquals(2, traces.size)
        assertTrue(traces.all { it.scriptExecution == ScriptExecution.CANCELLED }, traces.map { it.scriptExecution }.toString())
    }

    @Test
    fun aWaitingScriptCallEndsWhenItsRunIsCancelled() = runTest {
        val h = AutomationHarness(this)
        h.start()
        h.system.scripts.save(
            "slow",
            Yaml.parse("mode: queued\nmax: 5\nsequence:\n  - delay: \"00:00:10\"\n  - service: test.record\n    data: {tag: slow}") as JsonObject,
        )
        testScheduler.runCurrent()
        val first = async { runCatching { h.system.scripts.run("slow", emptyMap(), wait = false) } }
        val second = async { runCatching { h.system.scripts.run("slow", emptyMap(), wait = true) } }
        testScheduler.runCurrent()
        h.system.scripts.stopScript("slow")
        testScheduler.runCurrent()
        assertTrue(second.isCompleted, "a cancelled, waiting run must not hang the caller")
        assertTrue(second.await().isFailure)
        first.await()
    }

    @Test
    fun restartCancelsTheActiveRunAndRunsTheNewOne() = runTest {
        val controller = RunController(this, RunMode.RESTART, 1)
        val log = mutableListOf<String>()
        controller.start { delay(10.seconds); log += "first" }
        testScheduler.runCurrent()
        val (outcome, _) = controller.start { log += "second" }
        assertEquals(RunController.Outcome.STARTED, outcome)
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("second"), log)
    }

    @Test
    fun persistedStateIsWrittenOnceChangesSettle() = runTest {
        val h = AutomationHarness(this)
        h.start()
        h.automation("triggers: [{trigger: event, event_type: never}]\nactions: [{service: test.record, data: {tag: x}}]")
        h.system.automations.trigger("a1")
        testScheduler.runCurrent()
        assertNull(h.store.read(AutomationManager.KEY_STATE), "written at once instead of debounced")
        h.advance(3.seconds)
        assertTrue(h.store.read(AutomationManager.KEY_STATE)!!.contains("last_triggered"))
    }

    @Test
    fun reloadKeepsLastTriggeredAndRunningAutomations() = runTest {
        val h = AutomationHarness(this)
        h.start()
        h.automation("triggers: [{trigger: event, event_type: never}]\nactions: [{service: test.record, data: {tag: x}}]")
        h.system.automations.trigger("a1")
        testScheduler.runCurrent()
        val before = assertNotNull(h.system.automations.instance("a1")?.lastTriggered)
        h.system.automations.reload()
        testScheduler.runCurrent()
        val inst = assertNotNull(h.system.automations.instance("a1"))
        assertEquals(before, inst.lastTriggered)
        assertTrue(inst.enabled)
        assertEquals("on", h.state(inst.entityId))
    }

    @Test
    fun aForTimerRestartsWhenTheValueChangesAgain() = runTest {
        val h = AutomationHarness(this)
        h.set("binary_sensor.door", "off")
        h.start()
        h.automation(
            """
            triggers:
              - trigger: state
                entity_id: binary_sensor.door
                to: "on"
                for: "00:00:05"
            actions: [{service: test.record, data: {tag: fired}}]
            """.trimIndent(),
        )
        h.set("binary_sensor.door", "on")   // timer until t+5
        h.advance(2.seconds)
        h.set("binary_sensor.door", "off")  // cancels it
        h.advance(1.seconds)
        h.set("binary_sensor.door", "on")   // timer until t+8
        h.advance(4.seconds)                // t=7: not yet
        assertEquals(emptyList(), h.recorded())
        h.advance(2.seconds)                // t=9: fired once
        assertEquals(listOf("fired"), h.recorded())
    }

    @Test
    fun aLegacyRuleThatIsDisabledNeverFires() = runTest {
        val h = AutomationHarness(this)
        h.set("light.kitchen", "off")
        h.start()
        val config = Yaml.parse("triggers: [{trigger: state, entity_id: light.kitchen, to: on}]\nactions: [{service: test.record, data: {tag: fired}}]") as JsonObject
        h.system.automations.setExternal("legacy", listOf(JsonObject(config + ("id" to JsonPrimitive("legacy_rule")))), mapOf("legacy_rule" to false))
        testScheduler.runCurrent()
        val inst = assertNotNull(h.system.automations.instance("legacy_rule"))
        assertFalse(inst.enabled)
        h.set("light.kitchen", "on")
        assertEquals(emptyList(), h.recorded())
    }
}
