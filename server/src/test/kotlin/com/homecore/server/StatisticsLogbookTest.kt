package com.homecore.server

import com.homecore.server.recorder.Logbook
import com.homecore.server.recorder.Recorder
import com.homecore.server.recorder.Statistics
import com.homecore.smarthome.entity.EntityRuntime
import com.homecore.smarthome.entity.TimeSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.Instant
import kotlinx.datetime.TimeZone
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

class StatisticsLogbookTest {
    private val t0 = Instant.parse("2026-12-01T10:00:00Z")
    private var clock = t0
    private val runtime = EntityRuntime(time = TimeSource { clock })
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val dir = Files.createTempDirectory("stats-test")
    private val recorder = Recorder(dir.resolve("homecore.db"), commitInterval = 20.milliseconds, now = { clock }).also { it.start(scope, runtime.bus.events) }
    private val stats = Statistics(recorder, now = { clock })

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

    private fun temp(at: Instant, v: String) = setAt(at, "sensor.temp", v) { put("state_class", "measurement"); put("unit_of_measurement", "°C"); put("friendly_name", "Temp") }
    private fun meter(at: Instant, v: String) = setAt(at, "sensor.energy", v) { put("state_class", "total_increasing"); put("unit_of_measurement", "kWh") }

    @Test
    fun compilesMeanMinMaxPerSlotAndHour() = runBlocking {
        // Slot 10:00-10:05: 20 for 2 min, 30 for 3 min -> mean 26.
        temp(t0, "20")
        temp(t0 + 2.minutes, "30")
        // Slot 10:05-10:10: no change, carries 30.
        recorder.flush()
        assertEquals(1, stats.compileSlot(t0.toEpochMilliseconds()))
        assertEquals(1, stats.compileSlot(t0.toEpochMilliseconds() + Statistics.SLOT_MS))
        val rows = stats.during(t0, t0 + 10.minutes, listOf("sensor.temp"), "5minute").getValue("sensor.temp")
        assertEquals(2, rows.size)
        assertEquals(26.0, rows[0].point.mean!!, 1e-9)
        assertEquals(20.0, rows[0].point.min)
        assertEquals(30.0, rows[0].point.max)
        assertEquals(30.0, rows[1].point.mean!!, 1e-9)
        // Recompiling a slot rewrites it, never doubles.
        stats.compileSlot(t0.toEpochMilliseconds())
        assertEquals(2, stats.during(t0, t0 + 10.minutes, listOf("sensor.temp"), "5minute").getValue("sensor.temp").size)
        // The hour folds what exists.
        stats.compileHour(t0.toEpochMilliseconds())
        val hour = stats.during(t0, t0 + 1.hours, listOf("sensor.temp"), "hour").getValue("sensor.temp").single()
        assertEquals(28.0, hour.point.mean!!, 1e-9)
        assertEquals(20.0, hour.point.min)
        assertEquals(30.0, hour.point.max)
        val meta = stats.list().single()
        assertEquals("°C", meta.unit)
        assertEquals("Temp", meta.name)
    }

    @Test
    fun totalIncreasingSumsAcrossResetsAndSlots() = runBlocking {
        meter(t0, "100.0")
        meter(t0 + 1.minutes, "101.5")
        meter(t0 + 6.minutes, "102.0")
        meter(t0 + 7.minutes, "0.4")   // meter was replaced: counts from zero
        meter(t0 + 8.minutes, "1.4")
        recorder.flush()
        val s0 = t0.toEpochMilliseconds()
        stats.compileSlot(s0)
        stats.compileSlot(s0 + Statistics.SLOT_MS)
        stats.compileHour(s0)
        val rows = stats.during(t0, t0 + 10.minutes, listOf("sensor.energy"), "5minute").getValue("sensor.energy")
        assertEquals(1.5, rows[0].point.sum!!, 1e-9)
        // 102.0-101.5 = 0.5, reset to 0.4 adds 0.4, then +1.0.
        assertEquals(1.5 + 0.5 + 0.4 + 1.0, rows[1].point.sum!!, 1e-9)
        assertEquals(1.4, rows[1].point.state)
        assertEquals(1.9, rows[1].change!!, 1e-9)
        val day = stats.during(t0, t0 + 2.hours, listOf("sensor.energy"), "day", TimeZone.UTC).getValue("sensor.energy").single()
        assertEquals(3.4, day.point.sum!!, 1e-9)
        assertNull(stats.during(t0, t0 + 1.hours, listOf("sensor.nothing"), "hour")["sensor.nothing"])
    }

    @Test
    fun catchUpCompilesMissedSlots() = runBlocking {
        temp(t0, "10")
        temp(t0 + 20.minutes, "12")
        recorder.flush()
        clock = t0 + 1.hours + 2.minutes
        stats.catchUp()
        val rows = stats.during(t0, t0 + 1.hours, listOf("sensor.temp"), "5minute").getValue("sensor.temp")
        assertEquals(12, rows.size.coerceAtMost(12))
        assertTrue(rows.size >= 4)
        assertNotNull(stats.during(t0, t0 + 1.hours, listOf("sensor.temp"), "hour")["sensor.temp"]?.firstOrNull())
    }

    @Test
    fun logbookListsStateChangesAndEventsAndSkipsNoise() = runBlocking {
        setAt(t0, "light.lamp", "off") { put("friendly_name", "Lamp") }
        setAt(t0 + 5.minutes, "light.lamp", "on") { put("friendly_name", "Lamp") }
        setAt(t0 + 6.minutes, "light.lamp", "on") { put("friendly_name", "Lamp"); put("brightness", 100) } // attribute only
        temp(t0 + 7.minutes, "21")                                                                        // unit: noise
        setAt(t0 + 8.minutes, "person.alex", "home") { put("friendly_name", "Alex") }
        clock = t0 + 9.minutes
        runtime.bus.fire("automation_triggered", buildJsonObject { put("name", "Evening"); put("entity_id", "automation.evening"); put("source", "time") })
        runtime.bus.fire("script_started", buildJsonObject { put("name", "Goodnight"); put("entity_id", "script.goodnight") })
        runtime.bus.fire("call_service", buildJsonObject { put("domain", "light") })
        recorder.flush()
        val entries = Logbook.query(recorder, t0 + 1.minutes, t0 + 1.hours)
        assertEquals(listOf("light.lamp", "person.alex", "automation.evening", "script.goodnight"), entries.map { it.entityId })
        assertEquals("on", entries[0].state)
        assertEquals("Lamp", entries[0].name)
        assertEquals("triggered", entries[2].message)
        assertEquals("started", entries[3].message)
        // Filtering and the reader's visibility.
        assertEquals(listOf("light.lamp"), Logbook.query(recorder, t0, t0 + 1.hours, listOf("light.lamp")).map { it.entityId }.distinct())
        assertTrue(Logbook.query(recorder, t0 + 1.minutes, t0 + 1.hours, visible = { !it.startsWith("person.") }).none { it.entityId == "person.alex" })
        // The limit keeps the newest.
        assertEquals(listOf("automation.evening", "script.goodnight"), Logbook.query(recorder, t0 + 1.minutes, t0 + 1.hours, limit = 2).map { it.entityId })
    }
}
