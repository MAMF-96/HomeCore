package com.homecore.smarthome.entity

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class StateMachineTest {
    private val time = FakeTime()
    private val bus = EventBus(time)
    private val sm = StateMachine(bus, time)
    private fun attrs(b: Int) = buildJsonObject { put("brightness", b) }

    @Test
    fun publishesOnlyRealChanges() = runTest {
        val changes = mutableListOf<StateChange>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { sm.changes.toList(changes) }

        val first = sm.set("light.kitchen", "on", attrs(10))
        time.advance()
        val same = sm.set("light.kitchen", "on", attrs(10))
        assertSame(first, same, "identical state + attributes is not a change")
        assertEquals(1, changes.size)
        assertNull(changes[0].oldState)

        time.advance()
        val attrOnly = sm.set("light.kitchen", "on", attrs(20))
        assertEquals(first.lastChanged, attrOnly.lastChanged, "attribute change keeps last_changed")
        assertEquals(time.now, attrOnly.lastUpdated)

        time.advance()
        val off = sm.set("light.kitchen", "off", attrs(20))
        assertEquals(time.now, off.lastChanged)
        assertEquals(3, changes.size)
        assertEquals("on", changes[2].oldState?.state)
        assertEquals("off", changes[2].newState?.state)
    }

    @Test
    fun forceUpdateRepublishesUnchangedState() = runTest {
        val changes = mutableListOf<StateChange>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { sm.changes.toList(changes) }
        val a = sm.set("sensor.t", "21.5")
        time.advance()
        val b = sm.set("sensor.t", "21.5", forceUpdate = true)
        assertEquals(2, changes.size)
        assertEquals(a.lastChanged, b.lastChanged)
        assertTrue(b.lastUpdated > a.lastUpdated)
    }

    @Test
    fun removeFiresStateChangedWithNullNewState() = runTest {
        val events = mutableListOf<Event>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { bus.subscribe(EventTypes.STATE_CHANGED).toList(events) }
        sm.set("switch.plug", "on")
        assertTrue(sm.remove("switch.plug"))
        assertFalse(sm.remove("switch.plug"))
        assertNull(sm["switch.plug"])
        assertEquals(2, events.size)
        assertEquals("switch.plug", events[0].data["entity_id"]?.jsonPrimitive?.content)
        assertEquals(JsonNull, events[0].data["old_state"])
        assertEquals("on", events[0].data["new_state"]!!.jsonObject["state"]!!.jsonPrimitive.content)
        assertEquals(JsonNull, events[1].data["new_state"])
    }

    @Test
    fun contextIsCarriedAndIdsValidated() {
        val ctx = Context(userId = "u1")
        assertEquals(ctx, sm.set("climate.ac", "cool", JsonObject(emptyMap()), context = ctx).context)
        assertEquals(listOf("climate.ac"), sm.entityIds("climate"))
        assertFailsWith<IllegalArgumentException> { sm.set("Bad Id", "on") }
        assertFailsWith<IllegalArgumentException> { sm.set("nodot", "on") }
        assertEquals(26, newContextId().length)
    }

    @Test
    fun setAllAppliesBatchAtomicallyThenPublishes() = runTest {
        val changes = mutableListOf<StateChange>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { sm.changes.toList(changes) }
        sm.set("switch.old", "on")
        val res = sm.setAll(
            listOf(StateUpdate("light.a", "on"), StateUpdate("sensor.b", "1"), StateUpdate("switch.old", "on")),
            removeIds = listOf("switch.old"),
        )
        assertEquals(3, res.size)
        assertEquals(setOf("light.a", "sensor.b"), sm.states.value.keys)
        assertEquals(listOf("switch.old", "light.a", "sensor.b", "switch.old"), changes.map { it.entityId })
        assertTrue(sm.setAll(listOf(StateUpdate("light.a", "on"))).isEmpty(), "no-op batch publishes nothing")
    }
}
