package com.homecore.server

import com.homecore.server.recorder.Recorder
import com.homecore.smarthome.entity.EntityRuntime
import com.homecore.smarthome.entity.TimeSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.Instant
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

class RecorderTest {
    private val t0 = Instant.parse("2026-12-01T10:00:00Z")
    private var clock = t0
    private val runtime = EntityRuntime(time = TimeSource { clock })
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val dir = Files.createTempDirectory("recorder-test")
    private val recorder = Recorder(dir.resolve("homecore.db"), keepDays = 10, commitInterval = 20.milliseconds, now = { clock })
        .also { it.start(scope, runtime.bus.events) }

    @AfterTest
    fun tearDown() {
        recorder.close()
        scope.cancel()
        dir.toFile().deleteRecursively()
    }

    private fun setAt(at: Instant, entityId: String, state: String, block: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit = {}) {
        clock = at
        runtime.states.set(entityId, state, buildJsonObject(block))
    }

    @Test
    fun recordsAndQueriesStatesWithStartState() = runBlocking {
        setAt(t0, "switch.plug", "off") { put("friendly_name", "Plug") }
        setAt(t0 + 10.minutes, "switch.plug", "on") { put("friendly_name", "Plug") }
        setAt(t0 + 20.minutes, "sensor.temp", "21.5") { put("unit_of_measurement", "°C") }
        setAt(t0 + 30.minutes, "switch.plug", "off") { put("friendly_name", "Plug") }
        recorder.flush()

        val all = recorder.statesDuring(t0 + 5.minutes, t0 + 1.hours)
        val plug = all.getValue("switch.plug")
        // Start state (off at t0) clamped to the start, then on, then off.
        assertEquals(listOf("off", "on", "off"), plug.map { it.state })
        assertEquals(t0 + 5.minutes, plug.first().lastUpdated)
        assertEquals("Plug", plug[1].attributes!!["friendly_name"]!!.jsonPrimitive.content)
        assertEquals(listOf("21.5"), all.getValue("sensor.temp").map { it.state })

        val filtered = recorder.statesDuring(t0 + 5.minutes, t0 + 15.minutes, listOf("switch.plug"), includeStartState = false, noAttributes = true)
        assertEquals(listOf("switch.plug"), filtered.keys.toList())
        assertEquals(listOf("on"), filtered.getValue("switch.plug").map { it.state })
        assertNull(filtered.getValue("switch.plug").single().attributes)

        assertTrue(recorder.statesDuring(t0, t0 + 1.hours, listOf("light.unknown")).isEmpty())
    }

    @Test
    fun identicalAttributesAreStoredOnce() = runBlocking {
        setAt(t0, "switch.a", "off") { put("friendly_name", "A") }
        setAt(t0 + 1.minutes, "switch.a", "on") { put("friendly_name", "A") }
        setAt(t0 + 2.minutes, "switch.a", "off") { put("friendly_name", "A") }
        recorder.flush()
        val counts = recorder.counts()
        assertEquals(3L, counts["states"])
        assertEquals(1L, counts["state_attributes"])
    }

    @Test
    fun credentialsAreRedactedBeforeStorage() = runBlocking {
        setAt(t0, "camera.cam", "streaming") {
            put("stream_url", "rtsp://admin:hunter2@10.0.0.2/live")
            put("password", "hunter2")
        }
        recorder.flush()
        val row = recorder.statesDuring(t0, t0 + 1.minutes).getValue("camera.cam").single()
        assertEquals("rtsp://10.0.0.2/live", row.attributes!!["stream_url"]!!.jsonPrimitive.content)
        assertFalse(row.attributes.toString().contains("hunter2"))
    }

    @Test
    fun purgeDropsOldRowsAndOrphans() = runBlocking {
        setAt(t0, "switch.old", "on") { put("friendly_name", "Old") }
        setAt(t0 + 1.days, "switch.new", "on") { put("friendly_name", "New") }
        runtime.bus.fire("call_service", buildJsonObject { put("domain", "switch") })
        recorder.flush()
        assertEquals(2L, recorder.counts()["states"])

        clock = t0 + 11.days // keepDays = 10: switch.old (t0) is older than the cutoff, switch.new is not
        val removed = recorder.purge()
        assertEquals(1, removed)
        val counts = recorder.counts()
        assertEquals(1L, counts["states"])
        assertEquals(1L, counts["state_attributes"])
        assertEquals(1L, counts["states_meta"])
        assertEquals(1L, counts["events"])
        val left = recorder.statesDuring(t0, t0 + 20.days)
        assertEquals(setOf("switch.new"), left.keys)

        // Writes still work after a purge (id caches were reset).
        setAt(t0 + 11.days, "switch.old", "off")
        recorder.flush()
        assertEquals(2L, recorder.counts()["states"])
    }

    @Test
    fun recordsNonStateEvents() = runBlocking {
        clock = t0
        runtime.bus.fire("call_service", buildJsonObject { put("domain", "light"); put("token", "abc") })
        recorder.flush()
        val events = recorder.eventsDuring(t0 - 1.minutes, t0 + 1.minutes)
        assertEquals("call_service", events.single().eventType)
        assertFalse("token" in events.single().data)
    }
}
