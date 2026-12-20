package com.homecore.smarthome.template

import com.homecore.smarthome.entity.EntityState
import kotlinx.datetime.Instant
import kotlinx.datetime.TimeZone
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

class TemplateTest {
    private val now = Instant.parse("2026-12-20T10:30:15Z")
    private val states = mutableMapOf<String, EntityState>()
    private val host = object : TemplateHost {
        override fun state(entityId: String) = states[entityId]
        override fun allStates() = states.values
        override fun now() = now
        // Fixed +01:00 (Amsterdam in winter): wasm has no tz database in tests.
        override val timeZone = TimeZone.of("UTC+01:00")
    }

    private fun put(id: String, state: String, vararg attrs: Pair<String, Any>) {
        states[id] = EntityState(id, state, buildJsonObject {
            attrs.forEach { (k, v) -> when (v) { is Number -> put(k, v); is Boolean -> put(k, v); else -> put(k, v.toString()) } }
        }, now, now)
    }

    private fun r(t: String, vars: Map<String, Any?> = emptyMap()) = Template(t).render(host, vars)
    private fun n(t: String, vars: Map<String, Any?> = emptyMap()) = Template(t).renderNative(host, vars)

    @Test
    fun stateFunctions() {
        put("sensor.temp", "21.5", "unit_of_measurement" to "°C", "friendly_name" to "Living temp")
        put("light.kitchen", "on", "brightness" to 128)
        assertEquals("21.5", r("{{ states('sensor.temp') }}"))
        assertEquals("unknown", r("{{ states('sensor.nope') }}"))
        assertEquals(true, n("{{ is_state('light.kitchen', 'on') }}"))
        assertEquals(true, n("{{ is_state('light.kitchen', ['off', 'on']) }}"))
        assertEquals(128L, n("{{ state_attr('light.kitchen', 'brightness') }}"))
        assertEquals(true, n("{{ is_state_attr('light.kitchen', 'brightness', 128) }}"))
        assertEquals("on", r("{{ states.light.kitchen.state }}"))
        assertEquals("Living temp", r("{{ states.sensor.temp.name }}"))
        assertEquals(128L, n("{{ states.light.kitchen.attributes.brightness }}"))
        assertEquals(true, n("{{ has_value('sensor.temp') }}"))
        assertEquals(2L, n("{{ states | count }}"))
        assertEquals("light.kitchen", r("{{ states.light | map(attribute='entity_id') | join(',') }}"))
        assertEquals("21.5 °C", r("{{ states('sensor.temp', with_unit=True) }}"))
    }

    @Test
    fun filtersAndArithmetic() {
        put("sensor.temp", "21.5")
        assertEquals(23.5, n("{{ states('sensor.temp') | float + 2 }}"))
        assertEquals(22L, n("{{ states('sensor.temp') | float | round }}"))
        assertEquals(21L, n("{{ '21.7' | int }}"))
        assertEquals(5L, n("{{ 'abc' | float(5) }}"))
        assertEquals(0.33, n("{{ (1 / 3) | round(2) }}"))
        assertEquals(3L, n("{{ 7 // 2 }}"))
        assertEquals(1L, n("{{ -7 % 2 }}"))
        assertEquals(1024L, n("{{ 2 ** 10 }}"))
        assertEquals("ab", r("{{ 'a' ~ 'b' }}"))
        assertEquals("HELLO world", r("{{ 'hello' | upper }} {{ 'WORLD' | lower }}"))
        assertEquals("1, 2, 3", r("{{ [3, 1, 2] | sort | join(', ') }}"))
        assertEquals(6L, n("{{ [1, 2, 3] | sum }}"))
        assertEquals(3L, n("{{ [1, 3, 2] | max }}"))
        assertEquals("fallback", r("{{ undefined_var | default('fallback') }}"))
        assertEquals("21.0", r("{{ 21.0 }}"))
        assertEquals(listOf(1L, 2L), n("{{ [1, 2] }}"))
        assertEquals(mapOf("a" to 1L), n("{{ {'a': 1} }}"))
        assertEquals(true, n("{{ 'x' in ['x', 'y'] and 3 > 2 }}"))
        assertEquals("yes", r("{{ 'yes' if 3 > 2 else 'no' }}"))
        assertEquals("b", r("{{ 'abc'[1] }}"))
        assertEquals(listOf(2L, 3L), n("{{ [1, 2, 3][1:] }}"))
        assertTrue(r("{{ 'kitchen_light' | regex_match('^kitchen') }}") == "True")
        assertEquals("a-b", r("{{ 'a_b' | regex_replace('_', '-') }}"))
        assertEquals(listOf(2L, 4L), n("{{ [1, 2, 3, 4] | select('even') | list }}"))
        assertEquals("{\"a\":1}", r("{{ {'a': 1} | to_json }}"))
        assertEquals(1L, n("{{ ('{\"a\": 1}' | from_json).a }}"))
    }

    @Test
    fun statementsAndTests() {
        assertEquals("a,b,c", r("{% for x in ['a','b','c'] %}{{ x }}{% if not loop.last %},{% endif %}{% endfor %}"))
        assertEquals("big", r("{% set v = 10 %}{% if v > 5 %}big{% elif v > 2 %}mid{% else %}small{% endif %}"))
        assertEquals("3", r("{% set ns = namespace(n=0) %}{% for i in range(3) %}{% set ns.n = ns.n + 1 %}{% endfor %}{{ ns.n }}"))
        assertEquals("x", r("  {%- if true -%}  x  {%- endif -%}  "))
        assertEquals(true, n("{{ none is none and 5 is number and 'a' is string and x is not defined }}"))
        assertEquals("ok", r("{# comment #}ok"))
        assertEquals("empty", r("{% for x in [] %}{{ x }}{% else %}empty{% endfor %}"))
    }

    @Test
    fun timeFunctionsUseTheHomeTimeZone() {
        assertEquals(11L, n("{{ now().hour }}"))
        assertEquals(6L, n("{{ now().weekday() }}"), "Sunday")
        assertEquals(now.epochSeconds.toDouble(), n("{{ as_timestamp(now()) }}"))
        assertEquals("2026-12-20 11:30", r("{{ now().strftime('%Y-%m-%d %H:%M') }}"))
        assertEquals(1800.0, n("{{ (today_at('12:00') - now()).total_seconds() + 15 }}"))
        assertEquals(1.0, n("{{ as_timestamp('1970-01-01T00:00:01Z') }}"))
        assertEquals("11:30", r("{{ (now() + timedelta(hours=1)).strftime('%H:%M') | replace('12', '11') }}"))
        assertTrue(Template("{{ now() }}").renderWithInfo(host).usesNow)
    }

    @Test
    fun variablesAndTriggerData() {
        put("light.x", "on")
        val trig = mapOf("to_state" to TemplateState(states.getValue("light.x"), TimeZone.UTC), "id" to "t1")
        assertEquals("on t1", r("{{ trigger.to_state.state }} {{ trigger.id }}", mapOf("trigger" to trig)))
        assertEquals(42L, n("{{ answer }}", mapOf("answer" to 42L)))
    }

    @Test
    fun nativeResultParsing() {
        assertEquals(5L, n("{{ '5' }}"))
        assertEquals("05", n("{{ '05' }}"))
        assertEquals(1.5, n("x{{ '' }}".replace("x", "1.5")))
        assertEquals(true, n("{{ 'True' }}"))
        assertEquals("on", n("{{ 'on' }}"))
        assertEquals(listOf(1L, 2L), n("[{{ 1 }}, 2]"))
    }

    @Test
    fun renderInfoTracksEntities() {
        put("sensor.a", "1")
        val info = Template("{{ states('sensor.a') | int + states.sensor.b.state | default(0) | int }}").renderWithInfo(host)
        assertTrue(info.dependsOn("sensor.a"))
        assertTrue(info.dependsOn("sensor.b"))
        assertTrue(!info.dependsOn("sensor.c"))
    }

    @Test
    fun sandboxLimits() {
        assertFailsWith<TemplateException> { r("{% for i in range(100000) %}{% endfor %}") }
        assertFailsWith<TemplateException> { r("{% for i in range(10000) %}{% for j in range(10000) %}{% endfor %}{% endfor %}") }
        assertFailsWith<TemplateException> { r("{{ 'x' * 100000000 }}") }
        assertFailsWith<TemplateException> { Template("{% for i in range(9000) %}{% for j in range(9000) %}{{ i }}{% endfor %}{% endfor %}", TemplateLimits(maxSteps = Int.MAX_VALUE, maxOutput = Int.MAX_VALUE, timeout = 50.milliseconds)).render(host) }
        assertFailsWith<TemplateException> { r("{{ foo.__class__.__mro__ }}") }
        assertFailsWith<TemplateException> { r("{{ undefined_fn() }}") }
        assertFailsWith<TemplateException> { r("{{ 'abc' | float }}") }
        assertFailsWith<TemplateException> { r("{% if %}") }
        assertFailsWith<TemplateException> { r("{{ 1 / 0 }}") }
        assertFailsWith<TemplateException> { r("{{ ((((((((((((((((((((((((((((((((((((((((((((((((((((((((((((((((((((1)))))))))))))))))))))))))))))))))))))))))))))))))))))))))))))))))))) }}") }
        assertEquals("", r("{{ undefined_thing }}"))
    }

    @Test
    fun pythonFloatFormatting() {
        assertEquals("0.30000000000000004", pyFloat(0.1 + 0.2))
        assertEquals("12345678.9", pyFloat(12345678.9))
        assertEquals("1e+16", pyFloat(1e16))
        assertEquals("-2.0", pyFloat(-2.0))
        assertEquals("None", pyStr(null))
        assertEquals("['a', 1]", pyStr(listOf("a", 1L)))
        assertEquals(JsonPrimitive(3L), valueToJson(3L))
    }
}
