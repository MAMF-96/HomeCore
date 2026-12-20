package com.homecore.smarthome.automation

import com.homecore.smarthome.yaml.Yaml
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class ModesScriptsScenesTest {
    private fun slow(mode: String, max: Int = 10) = """
        mode: $mode
        max: $max
        triggers: [{trigger: event, event_type: go}]
        actions:
          - action: test.record
            data: {tag: "start {{ trigger.event.data.n }}"}
          - delay: 10
          - action: test.record
            data: {tag: "end {{ trigger.event.data.n }}"}
    """.trimIndent()

    private fun AutomationHarness.go(n: Int) {
        runtime.bus.fire("go", buildJsonObject { put("n", n) })
        test.testScheduler.runCurrent()
    }

    @Test
    fun singleRejectsWhileRunning() = runTest {
        val h = AutomationHarness(this); h.start(); h.automation(slow("single"))
        h.go(1); h.advance(2.seconds); h.go(2); h.advance(20.seconds)
        assertEquals(listOf("start 1", "end 1"), h.recorded())
        assertEquals(listOf(ScriptExecution.FINISHED, ScriptExecution.FAILED_SINGLE), h.traces().map { it.scriptExecution })
        assertTrue(h.logs.any { "already running" in it.message })
    }

    @Test
    fun restartCancelsTheActiveRun() = runTest {
        val h = AutomationHarness(this); h.start(); h.automation(slow("restart"))
        h.go(1); h.advance(2.seconds); h.go(2); h.advance(20.seconds)
        assertEquals(listOf("start 1", "start 2", "end 2"), h.recorded())
        assertEquals(ScriptExecution.CANCELLED, h.traces().first().scriptExecution)
    }

    @Test
    fun queuedRunsInOrderUpToMax() = runTest {
        val h = AutomationHarness(this); h.start(); h.automation(slow("queued", max = 2))
        h.go(1); h.go(2); h.go(3)
        assertEquals("2", h.attr("automation.a1", "current"))
        h.advance(30.seconds)
        assertEquals(listOf("start 1", "end 1", "start 2", "end 2"), h.recorded())
        assertEquals(ScriptExecution.FAILED_MAX_RUNS, h.traces()[2].scriptExecution)
    }

    @Test
    fun parallelRunsConcurrentlyUpToMax() = runTest {
        val h = AutomationHarness(this); h.start(); h.automation(slow("parallel", max = 2))
        h.go(1); h.go(2); h.go(3)
        h.advance(11.seconds)
        assertEquals(listOf("start 1", "start 2", "end 1", "end 2"), h.recorded())
    }

    @Test
    fun tracesKeepTheLastFiveRuns() = runTest {
        val h = AutomationHarness(this); h.start()
        h.automation("""
            mode: parallel
            triggers: [{trigger: event, event_type: go}]
            actions: [{action: test.record, data: {tag: x}}]
        """.trimIndent())
        repeat(7) { h.go(it) }
        assertEquals(5, h.traces().size)
        val t = h.traces().last()
        assertEquals("event 'go'", t.trigger)
        val full = t.full()
        assertTrue("trigger/0" in full["trace"]!!.jsonObject)
        assertEquals(JsonPrimitive("a1"), full["item_id"])
    }

    @Test
    fun invalidAutomationBecomesUnavailableAndIsRejectedOnSave() = runTest {
        val h = AutomationHarness(this); h.start()
        assertFailsWith<ConfigException> { h.system.automations.save("bad", Yaml.parse("triggers: [{trigger: nope}]\nactions: []") as JsonObject) }
        h.system.automations.setExternal("legacy", listOf(Yaml.parse("{id: ext, alias: Ext, triggers: [{trigger: bogus}], actions: []}") as JsonObject))
        testScheduler.runCurrent()
        assertEquals("unavailable", h.state("automation.ext"))
        assertFailsWith<ConfigException> { h.system.automations.delete("ext") }
    }

    @Test
    fun automationsPersistAndRestoreEnabledState() = runTest {
        val h = AutomationHarness(this); h.start()
        h.automation("{alias: Persisted, triggers: [{trigger: event, event_type: go}], actions: [{action: test.record, data: {tag: p}}]}", id = "p1")
        h.runtime.services.call("automation", "turn_off", buildJsonObject { put("entity_id", "automation.persisted") }).getOrThrow()
        testScheduler.runCurrent()
        h.system.stop()
        val h2 = AutomationHarness(this, h.store); h2.start()
        assertEquals("off", h2.state("automation.persisted"))
        assertEquals(1, h2.system.automations.configs().size)
    }

    // ------------------------------------------------------------------ scripts

    @Test
    fun scriptsWithFieldsBlockingAndNonBlockingCalls() = runTest {
        val h = AutomationHarness(this); h.start()
        h.system.scripts.save("greet", Yaml.parse("""
            alias: Greet
            fields:
              who: {description: Name, default: world}
            sequence:
              - delay: 5
              - action: test.record
                data: {tag: "hello {{ who }}"}
        """.trimIndent()) as JsonObject)
        testScheduler.runCurrent()
        assertEquals("off", h.state("script.greet"))
        h.automation("""
            triggers: [{trigger: event, event_type: go}]
            actions:
              - action: script.greet
                data: {who: bob}
              - action: test.record
                data: {tag: after-script}
              - action: script.turn_on
                target: {entity_id: script.greet}
              - action: test.record
                data: {tag: after-turn-on}
        """.trimIndent())
        h.go(0)
        assertEquals("on", h.state("script.greet"))
        h.advance(5.seconds)
        assertEquals(listOf("hello bob", "after-script", "after-turn-on"), h.recorded())
        h.advance(5.seconds)
        assertEquals(listOf("hello bob", "after-script", "after-turn-on", "hello world"), h.recorded())
        assertEquals(2, h.system.traces.list("script", "greet").size)
        assertFailsWith<ConfigException> { h.system.scripts.save("turn_on", JsonObject(mapOf("sequence" to kotlinx.serialization.json.JsonArray(emptyList())))) }
    }

    @Test
    fun failingScriptFailsTheCaller() = runTest {
        val h = AutomationHarness(this); h.start()
        h.system.scripts.save("broken", Yaml.parse("sequence: [{action: test.fail}]") as JsonObject)
        testScheduler.runCurrent()
        val r = h.runtime.services.call("script", "broken")
        testScheduler.runCurrent()
        assertTrue(r.isFailure)
    }

    // ------------------------------------------------------------------ scenes

    @Test
    fun scenesApplyCaptureAndCreate() = runTest {
        val h = AutomationHarness(this)
        h.set("light.a", "on", buildJsonObject { put("brightness", 200) })
        h.set("switch.b", "off")
        h.start()
        h.system.helpers.create("input_number", json("name" to "Level", "min" to 0, "max" to 10))
        testScheduler.runCurrent()
        h.system.scenes.save("movie", buildJsonObject {
            put("name", "Movie")
            putJsonObject("entities") {
                putJsonObject("light.a") { put("state", "on"); put("brightness", 30) }
                put("switch.b", "on")
                put("input_number.level", "7")
            }
        })
        testScheduler.runCurrent()
        assertEquals("unknown", h.state("scene.movie"))
        h.runtime.services.call("scene", "turn_on", buildJsonObject { put("entity_id", "scene.movie") }).getOrThrow()
        testScheduler.runCurrent()
        assertEquals("30", h.attr("light.a", "brightness"))
        assertEquals("on", h.state("switch.b"))
        assertEquals("7.0", h.state("input_number.level"))
        assertTrue(h.state("scene.movie")!!.startsWith("2026-12-20T10:00"))

        // scene.create with a snapshot, change things, restore.
        h.runtime.services.call("scene", "create", buildJsonObject {
            put("scene_id", "before")
            put("snapshot_entities", kotlinx.serialization.json.JsonArray(listOf(JsonPrimitive("switch.b"), JsonPrimitive("light.a"))))
        }).getOrThrow()
        testScheduler.runCurrent()
        h.set("switch.b", "off"); h.set("light.a", "off")
        h.runtime.services.call("scene", "turn_on", buildJsonObject { put("entity_id", "scene.before") }).getOrThrow()
        testScheduler.runCurrent()
        assertEquals("on", h.state("switch.b"))
        assertEquals("on", h.state("light.a"))
        assertEquals(JsonPrimitive("on"), h.system.scenes.capture(listOf("switch.b"))["switch.b"])
    }

    // ------------------------------------------------------------------ blueprints

    @Test
    fun blueprintImportSubstitutionAndBuiltIns() = runTest {
        val h = AutomationHarness(this)
        h.set("binary_sensor.motion", "off")
        h.set("light.porch", "off")
        h.start()
        assertTrue(h.system.blueprints.list("automation").size >= 3)
        val bp = h.system.blueprints.import("""
            blueprint:
              name: Record on state
              domain: automation
              input:
                watched:
                  name: Entity
                tag:
                  name: Tag
                  default: default-tag
            triggers:
              - trigger: state
                entity_id: !input watched
                to: "on"
            actions:
              - action: test.record
                data:
                  tag: !input tag
        """.trimIndent())
        assertEquals("imported/record_on_state.yaml", bp.path)
        h.automation("""
            alias: From blueprint
            use_blueprint:
              path: imported/record_on_state.yaml
              input:
                watched: binary_sensor.motion
        """.trimIndent())
        h.automation("""
            alias: Motion light
            use_blueprint:
              path: homecore/motion_light.yaml
              input:
                motion_entity: binary_sensor.motion
                light_target: {entity_id: light.porch}
                no_motion_wait: 30
        """.trimIndent(), id = "a2")
        h.set("binary_sensor.motion", "on")
        assertEquals(listOf("default-tag"), h.recorded())
        assertEquals("on", h.state("light.porch"))
        h.set("binary_sensor.motion", "off")
        h.advance(31.seconds)
        assertEquals("off", h.state("light.porch"))
        assertFailsWith<ConfigException> {
            h.system.automations.save("bad", Yaml.parse("use_blueprint: {path: imported/record_on_state.yaml, input: {}}") as JsonObject)
        }
        assertFailsWith<ConfigException> { h.system.blueprints.import("blueprint: {name: X, domain: automation}\ntriggers: [{trigger: nope}]\nactions: []") }
        assertFailsWith<ConfigException> { h.system.blueprints.delete("homecore/motion_light.yaml", inUse = false) }
    }
}
