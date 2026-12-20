package com.homecore.smarthome.yaml

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** Regression tests: nesting and size caps of the YAML subset parser. */
class YamlLimitsTest {
    @Test
    fun deepFlowNestingIsCapped() {
        assertFailsWith<YamlException> { Yaml.parse("a: " + "[".repeat(150) + "]".repeat(150)) }
        val ok = Yaml.parse("a: " + "[".repeat(20) + "1" + "]".repeat(20)) as JsonObject
        assertEquals(true, ok["a"] is JsonArray)
    }

    @Test
    fun oversizedDocumentsAreRejected() {
        assertFailsWith<YamlException> { Yaml.parse("a: " + "x".repeat(Yaml.MAX_DOCUMENT_CHARS)) }
        assertFailsWith<YamlException> { Yaml.parseAny("[" + "1,".repeat(Yaml.MAX_DOCUMENT_CHARS) + "2]") }
    }

    @Test
    fun flowValuesSpanningTooManyLinesAreCapped() {
        val lines = listOf("a: [") + List(1_200) { "1," } + listOf("2]")
        assertFailsWith<YamlException> { Yaml.parse(lines.joinToString("\n")) }
    }

    @Test
    fun flowValuesAcrossLinesKeepTheirQuotingRules() {
        val text = "a: [\n  1,\n  'two, three',\n  {b: \"x]\"}\n]"
        val list = (Yaml.parse(text) as JsonObject)["a"] as JsonArray
        assertEquals(3, list.size)
        assertEquals("x]", ((list[2] as JsonObject)["b"] as kotlinx.serialization.json.JsonPrimitive).content)
    }
}
