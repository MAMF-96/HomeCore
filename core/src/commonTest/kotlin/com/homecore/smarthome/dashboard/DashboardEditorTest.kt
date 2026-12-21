package com.homecore.smarthome.dashboard

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DashboardEditorTest {
    private fun tile(e: String) = JsonObject(mapOf("type" to JsonPrimitive("tile"), "entity" to JsonPrimitive(e)))
    private val cfg = Lovelace.fromYaml("""
        title: T
        views:
          - title: One
            path: one
            cards:
              - {type: tile, entity: light.a}
              - {type: tile, entity: light.b}
              - {type: tile, entity: light.c}
          - title: Two
            type: sections
            sections:
              - cards:
                  - {type: heading, heading: Kitchen}
    """.trimIndent()).config

    private fun DashboardEditorState.entities(view: Int = 0) = doc.views[view].cards.map { (it.config["entity"] as JsonPrimitive).content }

    @Test fun roundTripWithoutEdits() {
        val s = DashboardEditorState.of(cfg)
        assertEquals(cfg, s.config)
        assertFalse(s.dirty)
        // Keys are unique across views, sections and cards.
        val keys = s.doc.views.flatMap { v -> listOf(v.key) + v.cards.map { it.key } + v.sections.orEmpty().flatMap { sec -> listOf(sec.key) + sec.cards.map { it.key } } }
        assertEquals(keys.size, keys.toSet().size)
    }

    @Test fun addMoveResizeUndoRedo() {
        var s = DashboardEditorState.of(cfg)
        s = s.reduce(EditorAction.AddCard(CardSlot(0), tile("light.d"), index = 1))
        assertEquals(listOf("light.a", "light.d", "light.b", "light.c"), s.entities())
        val dKey = s.selectedCard!!
        assertTrue(s.dirty)

        s = s.reduce(EditorAction.MoveCard(dKey, 3))
        assertEquals(listOf("light.a", "light.b", "light.c", "light.d"), s.entities())
        // Moving keeps the identity of the card.
        assertEquals(dKey, s.doc.views[0].cards[3].key)
        s = s.reduce(EditorAction.MoveCard(dKey, -5))
        assertEquals("light.d", s.entities().first())

        s = s.reduce(EditorAction.ResizeCard(dKey, 12))
        assertEquals(12, s.doc.card(dKey)!!.columns)

        s = s.reduce(EditorAction.Undo)
        assertEquals(6, s.doc.card(dKey)!!.columns)
        s = s.reduce(EditorAction.Undo)
        assertEquals(listOf("light.a", "light.b", "light.c", "light.d"), s.entities())
        s = s.reduce(EditorAction.Undo).reduce(EditorAction.Undo)
        assertEquals(cfg, s.config)
        assertFalse(s.canUndo)
        assertFalse(s.dirty)
        assertNull(s.selectedCard) // the selected card no longer exists
        s = s.reduce(EditorAction.Redo).reduce(EditorAction.Redo).reduce(EditorAction.Redo).reduce(EditorAction.Redo)
        assertEquals("light.d", s.entities().first())
        assertEquals(12, s.doc.views[0].cards[0].columns)
        assertFalse(s.canRedo)
        // A new edit drops the redo stack.
        s = s.reduce(EditorAction.Undo).reduce(EditorAction.RemoveCard(dKey))
        assertFalse(s.canRedo)
        assertEquals(listOf("light.a", "light.b", "light.c"), s.entities())
    }

    @Test fun noOpEditsDoNotPolluteHistory() {
        var s = DashboardEditorState.of(cfg)
        val k = s.doc.views[0].cards[0].key
        s = s.reduce(EditorAction.MoveCard(k, 0)).reduce(EditorAction.ResizeCard(k, 6)).reduce(EditorAction.UpdateCard(k, tile("light.a")))
        assertFalse(s.canUndo)
        assertEquals(s, s.reduce(EditorAction.RemoveCard(999)))
    }

    @Test fun typingCoalescesIntoOneUndoStep() {
        var s = DashboardEditorState.of(cfg)
        val k = s.doc.views[0].cards[0].key
        for (name in listOf("K", "Ki", "Kit", "Kitchen")) {
            s = s.reduce(EditorAction.UpdateCard(k, JsonObject(tile("light.a") + ("name" to JsonPrimitive(name))), coalesce = true))
        }
        assertEquals(1, s.undoStack.size)
        assertEquals("Kitchen", (s.doc.card(k)!!.config["name"] as JsonPrimitive).content)
        s = s.reduce(EditorAction.Undo)
        assertEquals(cfg, s.config)
        // A different card starts a new step.
        val k2 = s.doc.views[0].cards[1].key
        s = s.reduce(EditorAction.UpdateCard(k, tile("light.x"), coalesce = true)).reduce(EditorAction.UpdateCard(k2, tile("light.y"), coalesce = true))
        assertEquals(2, s.undoStack.size)
    }

    @Test fun moveBetweenViewsAndSections() {
        var s = DashboardEditorState.of(cfg)
        val k = s.doc.views[0].cards[1].key
        s = s.reduce(EditorAction.MoveCardTo(k, CardSlot(1, 0)))
        assertEquals(listOf("light.a", "light.c"), s.entities())
        assertEquals(listOf("heading", "tile"), s.doc.views[1].sections!![0].cards.map { it.type })
        assertEquals(CardSlot(1, 0) to 1, s.doc.locate(k))
        s = s.reduce(EditorAction.MoveCardTo(k, CardSlot(0), 0))
        assertEquals(listOf("light.b", "light.a", "light.c"), s.entities())
        s = s.reduce(EditorAction.DuplicateCard(k))
        assertEquals(listOf("light.b", "light.b", "light.a", "light.c"), s.entities())
        assertNotEquals(k, s.selectedCard)
    }

    @Test fun views() {
        var s = DashboardEditorState.of(cfg)
        s = s.reduce(EditorAction.AddView("One"))
        assertEquals(2, s.selectedView)
        assertEquals("one-2", s.doc.views[2].view.path)
        s = s.reduce(EditorAction.UpdateView(2, "Three", "three", "mdi:star", ViewTypes.SECTIONS))
        assertEquals(ViewTypes.SECTIONS, s.config.views[2].type)
        assertEquals(listOf(LovelaceSection()), s.config.views[2].sections)
        s = s.reduce(EditorAction.AddSection(2, "Garage"))
        assertEquals("heading", s.config.views[2].sections!![1].cards[0]["type"].let { (it as JsonPrimitive).content })
        s = s.reduce(EditorAction.RemoveSection(2, 0))
        assertEquals(1, s.config.views[2].sections!!.size)
        s = s.reduce(EditorAction.MoveView(2, 0))
        assertEquals(listOf("Three", "One", "Two"), s.config.views.map { it.title })
        // Switching a sections view back to masonry keeps its cards.
        s = s.reduce(EditorAction.UpdateView(0, "Three", "three", "mdi:star", ViewTypes.MASONRY))
        assertEquals(listOf("heading"), s.config.views[0].cards.map { (it["type"] as JsonPrimitive).content })
        s = s.reduce(EditorAction.RemoveView(0))
        assertEquals(listOf("One", "Two"), s.config.views.map { it.title })
        s = s.reduce(EditorAction.SelectView(9))
        assertEquals(1, s.selectedView)
    }

    @Test fun replaceAllAndSave() {
        var s = DashboardEditorState.of(cfg)
        val other = Lovelace.fromYaml("views:\n  - title: Only\n    cards: []\n").config
        s = s.reduce(EditorAction.SelectView(1)).reduce(EditorAction.ReplaceAll(other))
        assertEquals(other, s.config)
        assertEquals(0, s.selectedView)
        assertTrue(s.dirty)
        s = s.reduce(EditorAction.MarkSaved(s.doc))
        assertFalse(s.dirty)
        s = s.reduce(EditorAction.Undo)
        assertEquals(cfg, s.config)
        assertTrue(s.dirty)
    }
}
