package com.homecore.smarthome.automation

import com.homecore.smarthome.yaml.Yaml
import com.homecore.smarthome.yaml.YamlException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class YamlTest {
    private val sample = """
        # Kitchen automation
        alias: "Kitchen: motion"
        description: >
          Turns the light on
          when there is motion.
        mode: queued
        max: 3
        triggers:
          - trigger: state
            entity_id:
              - binary_sensor.motion
            from: "off"
            to: on        # YAML 1.2: stays the string "on"
            for: "00:01:00"
        conditions:
        - condition: template
          value_template: "{{ states('sun.sun') == 'below_horizon' }}"
        actions:
          - action: light.turn_on
            target: {entity_id: [light.kitchen, light.hall], area_id: kitchen}
            data:
              brightness_pct: 50
              ratio: 0.5
              flag: true
              nothing: ~
          - delay: !input wait_time
          - variables:
              text: |
                line one
                line two
    """.trimIndent()

    @Test
    fun parsesHomeAssistantStyleYaml() {
        val o = Yaml.parse(sample).jsonObject
        assertEquals("Kitchen: motion", o["alias"]!!.jsonPrimitive.content)
        assertEquals("Turns the light on when there is motion.\n", o["description"]!!.jsonPrimitive.content)
        assertEquals(3L, o["max"]!!.jsonPrimitive.content.toLong())
        val trigger = o["triggers"]!!.jsonArray[0].jsonObject
        assertEquals("on", trigger["to"]!!.jsonPrimitive.content)
        assertEquals(true, trigger["to"]!!.jsonPrimitive.isString)
        assertEquals(listOf("binary_sensor.motion"), trigger["entity_id"]!!.jsonArray.map { it.jsonPrimitive.content })
        val conditions = o["conditions"]!!.jsonArray
        assertEquals(1, conditions.size)
        val action = o["actions"]!!.jsonArray[0].jsonObject
        assertEquals(listOf("light.kitchen", "light.hall"), action["target"]!!.jsonObject["entity_id"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals(JsonPrimitive(50), action["data"]!!.jsonObject["brightness_pct"])
        assertEquals(JsonPrimitive(0.5), action["data"]!!.jsonObject["ratio"])
        assertEquals(JsonPrimitive(true), action["data"]!!.jsonObject["flag"])
        assertEquals(kotlinx.serialization.json.JsonNull, action["data"]!!.jsonObject["nothing"])
        assertEquals(JsonObject(mapOf("!input" to JsonPrimitive("wait_time"))), o["actions"]!!.jsonArray[1].jsonObject["delay"])
        assertEquals("line one\nline two\n", o["actions"]!!.jsonArray[2].jsonObject["variables"]!!.jsonObject["text"]!!.jsonPrimitive.content)
        // And it is a valid automation.
        ConfigParser.automation(JsonObject(o + ("id" to JsonPrimitive("x"))).let { obj ->
            JsonObject(obj.mapValues { (k, v) -> if (k == "actions") JsonArray(v.jsonArray.take(1)) else v })
        })
    }

    @Test
    fun roundTripsThroughTheEmitter() {
        val o = Yaml.parse(sample)
        val again = Yaml.parse(Yaml.encode(o))
        assertEquals(o, again)
        val tricky = Json.parseToJsonElement("""{"a":"yes: no","b":"#x","c":"","d":"12","e":[[1,2],{"k":"v"}],"f":{},"g":"multi\nline\n","h":"  pad"}""")
        assertEquals(tricky, Yaml.parse(Yaml.encode(tricky)))
    }

    @Test
    fun rejectsWhatItDoesNotSupport() {
        assertFailsWith<YamlException> { Yaml.parse("a: &anchor 1") }
        assertFailsWith<YamlException> { Yaml.parse("a: !include other.yaml") }
        assertFailsWith<YamlException> { Yaml.parse("a: 1\na: 2") }
        assertEquals(Json.parseToJsonElement("""{"x":[1,2]}"""), Yaml.parseAny("""{"x":[1,2]}"""))
    }
}
