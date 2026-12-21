package com.homecore.smarthome.automation

import com.homecore.smarthome.entity.EntityRuntime
import com.homecore.smarthome.entity.ServiceCall
import com.homecore.smarthome.entity.TimeSource
import com.homecore.smarthome.storage.InMemoryKeyValueStore
import com.homecore.smarthome.yaml.Yaml
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.datetime.Instant
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.time.Duration

/** 2026-12-20T10:00:00Z (a Sunday). */
val TEST_START: Instant = Instant.parse("2026-12-20T10:00:00Z")

/**
 * An [AutomationSystem] on virtual time: the entity clock follows the test scheduler, so `delay`, `for:` and time
 * triggers are driven with [advance]. A fake integration provides `light.*` / `switch.*` (they set the state) and
 * records every call; `test.record` only records.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AutomationHarness(val test: TestScope, val store: InMemoryKeyValueStore = InMemoryKeyValueStore(), location: HomeLocation = HomeLocation(52.37, 4.89, timeZone = "UTC")) {
    val clock = TimeSource { Instant.fromEpochMilliseconds(TEST_START.toEpochMilliseconds() + test.testScheduler.currentTime) }
    val runtime = EntityRuntime(time = clock)
    val logs = mutableListOf<AutomationLog>()
    val notifications = mutableListOf<String>()
    val system = AutomationSystem(runtime, store, location, log = { logs += it }, notify = { _, m -> notifications += m })
    val calls = mutableListOf<ServiceCall>()

    init {
        for (domain in listOf("light", "switch")) {
            runtime.services.register(domain, "turn_on") { c -> calls += c; c.entityIds.forEach { set(it, "on", c.data) } }
            runtime.services.register(domain, "turn_off") { c -> calls += c; c.entityIds.forEach { set(it, "off") } }
            runtime.services.register(domain, "toggle") { c -> calls += c; c.entityIds.forEach { set(it, if (state(it) == "on") "off" else "on") } }
        }
        runtime.services.register("test", "record") { calls += it }
        runtime.services.register("test", "fail") { calls += it; throw IllegalStateException("boom") }
    }

    suspend fun start() {
        system.start(test.backgroundScope)
        test.runCurrent()
    }

    fun set(entityId: String, state: String, attributes: JsonObject = JsonObject(emptyMap())) {
        runtime.states.set(entityId, state, attributes)
        test.runCurrent()
    }

    fun state(entityId: String): String? = runtime.states[entityId]?.state
    fun attr(entityId: String, key: String): String? = (runtime.states[entityId]?.attributes?.get(key) as? JsonPrimitive)?.content

    fun advance(d: Duration) {
        test.advanceTimeBy(d)
        test.runCurrent()
    }

    fun recorded(): List<String> = calls.filter { it.domain == "test" && it.service == "record" }.map { (it.data["tag"] as? JsonPrimitive)?.content ?: "" }

    /** Saves a YAML automation and lets it attach. */
    suspend fun automation(yaml: String, id: String = "a1"): AutomationConfig {
        val cfg = system.automations.save(id, Yaml.parse(yaml) as JsonObject)
        test.runCurrent()
        return cfg
    }

    fun traces(id: String = "a1") = system.traces.list("automation", id)
}

fun json(vararg pairs: Pair<String, Any?>): JsonObject = buildJsonObject {
    pairs.forEach { (k, v) ->
        when (v) {
            null -> put(k, kotlinx.serialization.json.JsonNull)
            is String -> put(k, v)
            is Number -> put(k, v)
            is Boolean -> put(k, v)
            is kotlinx.serialization.json.JsonElement -> put(k, v)
            else -> put(k, v.toString())
        }
    }
}
