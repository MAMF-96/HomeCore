package com.homecore.smarthome.dashboard

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Regressions found in the Phase 3 review: scalar round trip, nesting limit, and the saved-state bookkeeping of the editor. */
class DashboardRegressionTest {
    private val json = Json

    @Test
    fun nonStringScalarsSurviveTheRoundTrip() {
        // A numeric title, path, icon or type is not read into its typed field, but it must not be dropped either.
        val config = Lovelace.parse(json.parseToJsonElement("""
            {"title": 2024, "views": [{"title": "Main", "path": 7, "icon": 3, "type": 5, "cards": []},
              {"cards": [{"type": "sections-x"}], "sections": [{"title": 9, "type": "grid", "cards": []}]}]}
        """.trimIndent())).config

        val out = config.toJson()
        assertEquals(JsonPrimitive(2024), out["title"])
        val views = out["views"] as JsonArray
        val first = views[0].jsonObject
        assertEquals(JsonPrimitive(7), first["path"])
        assertEquals(JsonPrimitive(3), first["icon"])
        assertEquals(JsonPrimitive(5), first["type"])
        assertEquals(JsonPrimitive("Main"), first["title"])
        val section = (views[1].jsonObject["sections"] as JsonArray)[0].jsonObject
        assertEquals(JsonPrimitive(9), section["title"])
        assertEquals(JsonPrimitive("grid"), section["type"])

        // And parsing the output again gives the same config.
        assertEquals(config, Lovelace.parse(out).config)
    }

    @Test
    fun cardsNestedPastTheLimitAreRefused() {
        var card = """{"type":"tile"}"""
        repeat(Lovelace.MAX_DEPTH + 8) { card = """{"type":"vertical-stack","cards":[$card]}""" }
        val text = """{"views":[{"cards":[$card]}]}"""
        assertFailsWith<DashboardException> { Lovelace.parse(json.parseToJsonElement(text)) }
    }

    @Test
    fun shallowNestingStillParses() {
        var card = """{"type":"tile"}"""
        repeat(3) { card = """{"type":"vertical-stack","cards":[$card]}""" }
        val config = Lovelace.parse(json.parseToJsonElement("""{"views":[{"cards":[$card]}]}""")).config
        assertEquals(1, config.views.size)
    }

    @Test
    fun markSavedClearsOnlyWhatWasSaved() {
        val base = DashboardEditorState.of(Lovelace.fromYaml("views:\n  - title: A\n    cards: []\n").config)
        val other = Lovelace.fromYaml("views:\n  - title: B\n    cards: []\n").config
        val edited = base.reduce(EditorAction.ReplaceAll(other))
        assertTrue(edited.dirty)

        // Saving an older snapshot (the doc as it was when the save started) must not mark the newer edit as saved.
        assertTrue(edited.reduce(EditorAction.MarkSaved(base.doc)).dirty)
        assertFalse(edited.reduce(EditorAction.MarkSaved(edited.doc)).dirty)
    }
}
