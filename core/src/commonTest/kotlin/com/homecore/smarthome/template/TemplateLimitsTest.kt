package com.homecore.smarthome.template

import com.homecore.smarthome.entity.EntityState
import kotlinx.datetime.Instant
import kotlinx.datetime.TimeZone
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** Regression tests for the sandbox limits: overflow-safe sizes, bounded parsing, no raw throwables out of a render. */
class TemplateLimitsTest {
    private val now = Instant.parse("2026-12-20T10:30:15Z")
    private val host = object : TemplateHost {
        override fun state(entityId: String): EntityState? =
            if (entityId == "sensor.broken") throw IllegalStateException("host broke") else null
        override fun allStates(): Collection<EntityState> = emptyList()
        override fun now() = now
        override val timeZone = TimeZone.UTC
    }

    /** Small output limit so that the checks can be hit with short strings. */
    private val small = TemplateLimits(maxOutput = 1000, maxItems = 100)

    private fun render(t: String, limits: TemplateLimits = TemplateLimits()) = Template(t, limits).render(host)

    @Test
    fun repetitionIsCheckedWithoutOverflowOrBuilding() {
        assertEquals("ababab", render("{{ 'ab' * 3 }}"))
        assertEquals("", render("{{ '' * 9223372036854775807 }}"))
        assertFailsWith<TemplateException> { render("{{ 'ab' * 9223372036854775807 }}") }
        assertFailsWith<TemplateException> { render("{{ 'ab' * 9223372036854775807 }}", small) }
        assertFailsWith<TemplateException> { render("{{ [1, 2] * 9223372036854775807 }}") }
        assertFailsWith<TemplateException> { render("{{ [1, 2] * 9223372036854775807 }}", small) }
    }

    @Test
    fun replaceJoinAndRegexReplaceRefuseOversizedResults() {
        assertFailsWith<TemplateException> { render("{{ ('x' * 600) | replace('x', 'yy') }}", small) }
        assertFailsWith<TemplateException> { render("{{ ['x' * 600, 'x' * 600] | join(',') }}", small) }
        assertFailsWith<TemplateException> { render("{{ ('a' * 500) | regex_replace('a', 'bbb') }}", small) }
        assertFailsWith<TemplateException> { render("{{ ('x' * 600) ~ ('y' * 600) }}", small) }
        assertEquals("ab", render("{{ 'aXbX' | replace('X', '') }}"))
        assertEquals("bb".repeat(100), render("{{ ('a' * 100) | regex_replace('a', 'bb') }}"))
        assertEquals("1-2", render("{{ [1, 2] | join('-') }}"))
    }

    @Test
    fun countIsNonOverlappingLikePython() {
        assertEquals("2", render("{{ 'aaaa'.count('aa') }}"))
        assertEquals("4", render("{{ 'abc'.count('') }}"))
        assertEquals("0", render("{{ 'abc'.count('z') }}"))
    }

    @Test
    fun indexingUsesALongRangeCheck() {
        // 2^32 truncated to Int is 0, which used to return the first element.
        assertEquals("", render("{{ [10, 20][4294967296] }}"))
        assertEquals("20", render("{{ [10, 20][-1] }}"))
    }

    @Test
    fun rangeOverflowIsAnErrorNotAWrapAround() {
        assertEquals("3", render("{{ range(0, 3) | list | length }}"))
        assertFailsWith<TemplateException> { render("{{ range(-9223372036854775807, 9223372036854775807) | list | length }}") }
        assertFailsWith<TemplateException> { render("{{ range(9223372036854775807, -9223372036854775807, -1) | list | length }}") }
    }

    @Test
    fun deepOperatorChainsAndNestingAreRefused() {
        val longChain = (1..200).joinToString(" + ") { "1" }
        assertFailsWith<TemplateException> { Template("{{ $longChain }}").ensureValid() }
        assertFailsWith<TemplateException> { Template("{{ ${"(".repeat(100)}1${")".repeat(100)} }}").ensureValid() }
        assertFailsWith<TemplateException> { Template("{{ 'a'${" | string".repeat(100)} }}").ensureValid() }
        assertFailsWith<TemplateException> { Template("${"{% if true %}".repeat(100)}x${"{% endif %}".repeat(100)}").ensureValid() }
        // A moderate chain still works.
        assertEquals("30", render("{{ ${(1..30).joinToString(" + ") { "1" }} }}"))
    }

    @Test
    fun sourceLengthIsCapped() {
        assertFailsWith<TemplateException> { Template("x".repeat(MAX_SOURCE_CHARS + 1) + "{{ 1 }}").ensureValid() }
    }

    @Test
    fun selfContainingNamespacesAreRefusedOrFailCleanly() {
        assertFailsWith<TemplateException> { render("{% set ns = namespace(x=1) %}{% set ns.x = ns %}{{ ns.x }}") }
        // Two namespaces holding each other: printing stops at the depth cap, not with a stack overflow.
        assertFailsWith<TemplateException> {
            render("{% set a = namespace(v=1) %}{% set b = namespace(v=0) %}{% set a.v = [b] %}{% set b.v = [a] %}{{ a }}")
        }
    }

    @Test
    fun throwablesFromTheHostBecomeTemplateExceptions() {
        assertFailsWith<TemplateException> { render("{{ states('sensor.broken') }}") }
    }
}
