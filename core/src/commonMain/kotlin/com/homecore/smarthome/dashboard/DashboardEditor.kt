package com.homecore.smarthome.dashboard

import kotlinx.serialization.json.JsonObject

/** A card with a stable editor key (survives moves, so lists keep their item identity). */
data class KeyedCard(val key: Long, val config: JsonObject) {
    val type: String? get() = config.str("type")
    val columns: Int get() = CardSchemas.columnsOf(config)
}

data class EditorSection(val key: Long, val section: LovelaceSection, val cards: List<KeyedCard>)

data class EditorView(val key: Long, val view: LovelaceView, val cards: List<KeyedCard>, val sections: List<EditorSection>?) {
    val title: String get() = view.title ?: view.path ?: "View"
}

/** Where a card list lives: a view's own cards ([section] null) or one section of a `sections` view. */
data class CardSlot(val view: Int, val section: Int? = null)

/** The dashboard being edited: views with keyed cards. Converts to and from [LovelaceConfig] losslessly. */
data class EditorDoc(val config: LovelaceConfig, val views: List<EditorView>) {
    fun toConfig(): LovelaceConfig = config.copy(views = views.map { v ->
        v.view.copy(
            cards = v.cards.map { it.config },
            sections = v.sections?.map { s -> s.section.copy(cards = s.cards.map { it.config }) },
        )
    })

    fun cardsAt(slot: CardSlot): List<KeyedCard>? {
        val v = views.getOrNull(slot.view) ?: return null
        return if (slot.section == null) v.cards else v.sections?.getOrNull(slot.section)?.cards
    }

    /** Slot and index of the card with [key]. */
    fun locate(key: Long): Pair<CardSlot, Int>? {
        views.forEachIndexed { vi, v ->
            v.cards.indexOfFirst { it.key == key }.takeIf { it >= 0 }?.let { return CardSlot(vi) to it }
            v.sections?.forEachIndexed { si, s ->
                s.cards.indexOfFirst { it.key == key }.takeIf { it >= 0 }?.let { return CardSlot(vi, si) to it }
            }
        }
        return null
    }

    fun card(key: Long): KeyedCard? = locate(key)?.let { (slot, i) -> cardsAt(slot)?.get(i) }

    internal fun withCards(slot: CardSlot, f: (List<KeyedCard>) -> List<KeyedCard>): EditorDoc = copy(views = views.mapIndexed { vi, v ->
        if (vi != slot.view) v
        else if (slot.section == null) v.copy(cards = f(v.cards))
        else v.copy(sections = v.sections?.mapIndexed { si, s -> if (si == slot.section) s.copy(cards = f(s.cards)) else s })
    })
}

sealed interface EditorAction {
    /** Adds [config] to [slot] at [index] (end when null) and selects it. */
    data class AddCard(val slot: CardSlot, val config: JsonObject, val index: Int? = null) : EditorAction
    data class RemoveCard(val key: Long) : EditorAction
    data class DuplicateCard(val key: Long) : EditorAction
    /** Moves a card within its list to [toIndex] (clamped). */
    data class MoveCard(val key: Long, val toIndex: Int) : EditorAction
    /** Moves a card to another list (another view or section) at [index] (end when null). */
    data class MoveCardTo(val key: Long, val slot: CardSlot, val index: Int? = null) : EditorAction
    /** Sets the width out of 12 columns. */
    data class ResizeCard(val key: Long, val columns: Int) : EditorAction
    /** Replaces a card's config. Consecutive updates of the same card with [coalesce] share one undo step (typing). */
    data class UpdateCard(val key: Long, val config: JsonObject, val coalesce: Boolean = false) : EditorAction
    data class AddView(val title: String, val icon: String? = null, val type: String = ViewTypes.MASONRY) : EditorAction
    data class UpdateView(val index: Int, val title: String?, val path: String?, val icon: String?, val type: String?) : EditorAction
    data class RemoveView(val index: Int) : EditorAction
    data class MoveView(val from: Int, val to: Int) : EditorAction
    data class AddSection(val view: Int, val title: String? = null) : EditorAction
    data class RemoveSection(val view: Int, val section: Int) : EditorAction
    data class SelectView(val index: Int) : EditorAction
    data class Select(val key: Long?) : EditorAction
    /** Replaces the whole dashboard (YAML editor, import). */
    data class ReplaceAll(val config: LovelaceConfig) : EditorAction
    data object Undo : EditorAction
    data object Redo : EditorAction
    /** [savedDoc] was saved: it becomes the clean state, so [DashboardEditorState.dirty] is false for it. Edits made after that are still dirty. */
    data class MarkSaved(val savedDoc: EditorDoc) : EditorAction
}

/**
 * State of the dashboard editor: the doc, undo/redo stacks (at most [MAX_HISTORY]), the selected view and card.
 * Pure: [reduce] returns a new state for each [EditorAction].
 */
data class DashboardEditorState(
    val doc: EditorDoc,
    val selectedView: Int = 0,
    val selectedCard: Long? = null,
    val undoStack: List<EditorDoc> = emptyList(),
    val redoStack: List<EditorDoc> = emptyList(),
    val savedDoc: EditorDoc = doc,
    internal val nextKey: Long = 1,
    internal val coalesceKey: Long? = null,
) {
    val canUndo: Boolean get() = undoStack.isNotEmpty()
    val canRedo: Boolean get() = redoStack.isNotEmpty()
    val dirty: Boolean get() = doc != savedDoc
    val config: LovelaceConfig get() = doc.toConfig()
    val currentView: EditorView? get() = doc.views.getOrNull(selectedView)

    companion object {
        const val MAX_HISTORY = 100

        fun of(config: LovelaceConfig): DashboardEditorState {
            var next = 1L
            val doc = keyed(config) { next++ }
            return DashboardEditorState(doc = doc, nextKey = next)
        }

        private fun keyed(config: LovelaceConfig, newKey: () -> Long): EditorDoc = EditorDoc(config, config.views.map { v ->
            EditorView(
                key = newKey(), view = v,
                cards = v.cards.map { KeyedCard(newKey(), it) },
                sections = v.sections?.map { s -> EditorSection(newKey(), s, s.cards.map { KeyedCard(newKey(), it) }) },
            )
        })
    }

    fun reduce(action: EditorAction): DashboardEditorState = when (action) {
        is EditorAction.Undo -> if (undoStack.isEmpty()) this else copy(
            doc = undoStack.last(), undoStack = undoStack.dropLast(1), redoStack = redoStack + doc, coalesceKey = null,
        ).clampSelection()
        is EditorAction.Redo -> if (redoStack.isEmpty()) this else copy(
            doc = redoStack.last(), redoStack = redoStack.dropLast(1), undoStack = (undoStack + doc).takeLast(MAX_HISTORY), coalesceKey = null,
        ).clampSelection()
        is EditorAction.MarkSaved -> copy(savedDoc = action.savedDoc)
        is EditorAction.SelectView -> copy(selectedView = action.index.coerceIn(0, (doc.views.size - 1).coerceAtLeast(0)), selectedCard = null, coalesceKey = null)
        is EditorAction.Select -> copy(selectedCard = action.key, coalesceKey = null)
        is EditorAction.AddCard -> {
            val list = doc.cardsAt(action.slot)
            if (list == null) this else {
                val card = KeyedCard(nextKey, action.config)
                val at = (action.index ?: list.size).coerceIn(0, list.size)
                edit(doc.withCards(action.slot) { it.toMutableList().apply { add(at, card) } }).copy(nextKey = nextKey + 1, selectedCard = card.key)
            }
        }
        is EditorAction.RemoveCard -> doc.locate(action.key)?.let { (slot, i) ->
            edit(doc.withCards(slot) { it.filterIndexed { idx, _ -> idx != i } }).copy(selectedCard = selectedCard.takeIf { it != action.key })
        } ?: this
        is EditorAction.DuplicateCard -> doc.locate(action.key)?.let { (slot, i) ->
            val copyCard = KeyedCard(nextKey, doc.cardsAt(slot)!![i].config)
            edit(doc.withCards(slot) { it.toMutableList().apply { add(i + 1, copyCard) } }).copy(nextKey = nextKey + 1, selectedCard = copyCard.key)
        } ?: this
        is EditorAction.MoveCard -> doc.locate(action.key)?.let { (slot, i) ->
            val list = doc.cardsAt(slot)!!
            val to = action.toIndex.coerceIn(0, list.size - 1)
            if (to == i) this else edit(doc.withCards(slot) { l -> l.toMutableList().apply { add(to, removeAt(i)) } })
        } ?: this
        is EditorAction.MoveCardTo -> {
            val from = doc.locate(action.key)
            val target = doc.cardsAt(action.slot)
            if (from == null || target == null) this
            else if (from.first == action.slot) reduce(EditorAction.MoveCard(action.key, action.index ?: (target.size - 1)))
            else {
                val card = doc.cardsAt(from.first)!![from.second]
                val removed = doc.withCards(from.first) { l -> l.filter { it.key != action.key } }
                val t = removed.cardsAt(action.slot)!!
                val at = (action.index ?: t.size).coerceIn(0, t.size)
                edit(removed.withCards(action.slot) { l -> l.toMutableList().apply { add(at, card) } })
            }
        }
        is EditorAction.ResizeCard -> doc.locate(action.key)?.let { (slot, i) ->
            val card = doc.cardsAt(slot)!![i]
            val next = CardSchemas.withColumns(card.config, action.columns)
            if (next == card.config) this else edit(doc.withCards(slot) { l -> l.map { if (it.key == action.key) it.copy(config = next) else it } })
        } ?: this
        is EditorAction.UpdateCard -> doc.locate(action.key)?.let { (slot, _) ->
            val nextDoc = doc.withCards(slot) { l -> l.map { if (it.key == action.key) it.copy(config = action.config) else it } }
            if (nextDoc == doc) this
            else if (action.coalesce && coalesceKey == action.key) copy(doc = nextDoc, redoStack = emptyList())
            else edit(nextDoc).copy(coalesceKey = if (action.coalesce) action.key else null)
        } ?: this
        is EditorAction.AddView -> {
            val title = action.title.ifBlank { "View ${doc.views.size + 1}" }
            val v = LovelaceView(
                title = title, path = uniquePath(slug(title)), icon = action.icon, type = action.type,
                sections = if (action.type == ViewTypes.SECTIONS) emptyList() else null,
            )
            val ev = EditorView(nextKey, v, emptyList(), if (action.type == ViewTypes.SECTIONS) emptyList() else null)
            edit(doc.copy(views = doc.views + ev)).copy(nextKey = nextKey + 1, selectedView = doc.views.size, selectedCard = null)
        }
        is EditorAction.UpdateView -> doc.views.getOrNull(action.index)?.let { ev ->
            val type = action.type ?: ev.view.type
            val toSections = type == ViewTypes.SECTIONS && ev.sections == null
            val fromSections = type != ViewTypes.SECTIONS && ev.sections != null
            var key = nextKey
            // Switching layout keeps the cards: sections are flattened into the view, or the cards move into one section.
            val nv = ev.copy(
                view = ev.view.copy(title = action.title?.ifBlank { null }, path = action.path?.ifBlank { null }, icon = action.icon?.ifBlank { null }, type = type),
                cards = if (fromSections) ev.cards + ev.sections!!.flatMap { it.cards } else if (toSections) emptyList() else ev.cards,
                sections = when {
                    fromSections -> null
                    toSections -> listOf(EditorSection(key++, LovelaceSection(), ev.cards))
                    else -> ev.sections
                },
            )
            edit(doc.copy(views = doc.views.mapIndexed { i, v -> if (i == action.index) nv else v })).copy(nextKey = key)
        } ?: this
        is EditorAction.RemoveView -> if (action.index !in doc.views.indices) this else {
            edit(doc.copy(views = doc.views.filterIndexed { i, _ -> i != action.index })).copy(selectedCard = null).clampSelection()
        }
        is EditorAction.MoveView -> if (action.from !in doc.views.indices) this else {
            val to = action.to.coerceIn(0, doc.views.size - 1)
            if (to == action.from) this else edit(doc.copy(views = doc.views.toMutableList().apply { add(to, removeAt(action.from)) })).copy(selectedView = to)
        }
        is EditorAction.AddSection -> doc.views.getOrNull(action.view)?.takeIf { it.sections != null }?.let { ev ->
            val cards = listOfNotNull(action.title?.let {
                KeyedCard(nextKey + 1, JsonObject(mapOf("type" to kotlinx.serialization.json.JsonPrimitive("heading"), "heading" to kotlinx.serialization.json.JsonPrimitive(it))))
            })
            val s = EditorSection(nextKey, LovelaceSection(), cards)
            edit(doc.copy(views = doc.views.mapIndexed { i, v -> if (i == action.view) v.copy(sections = v.sections!! + s) else v })).copy(nextKey = nextKey + 2)
        } ?: this
        is EditorAction.RemoveSection -> doc.views.getOrNull(action.view)?.sections?.takeIf { action.section in it.indices }?.let {
            edit(doc.copy(views = doc.views.mapIndexed { i, v -> if (i == action.view) v.copy(sections = v.sections!!.filterIndexed { si, _ -> si != action.section }) else v }))
        } ?: this
        is EditorAction.ReplaceAll -> {
            var next = nextKey
            val nd = EditorDoc(action.config, action.config.views.map { v ->
                EditorView(next++, v, v.cards.map { KeyedCard(next++, it) }, v.sections?.map { s -> EditorSection(next++, s, s.cards.map { KeyedCard(next++, it) }) })
            })
            edit(nd).copy(nextKey = next, selectedCard = null).clampSelection()
        }
    }

    private fun edit(next: EditorDoc): DashboardEditorState =
        copy(doc = next, undoStack = (undoStack + doc).takeLast(MAX_HISTORY), redoStack = emptyList(), coalesceKey = null)

    private fun clampSelection(): DashboardEditorState {
        val v = selectedView.coerceIn(0, (doc.views.size - 1).coerceAtLeast(0))
        val c = selectedCard?.takeIf { doc.locate(it) != null }
        return copy(selectedView = v, selectedCard = c)
    }

    private fun uniquePath(base: String): String {
        val used = doc.views.mapNotNull { it.view.path }.toSet()
        if (base !in used) return base
        var i = 2
        while ("$base-$i" in used) i++
        return "$base-$i"
    }

    private fun slug(s: String): String =
        s.lowercase().map { if (it.isLetterOrDigit() && it.code < 128) it else '-' }.joinToString("").trim('-').replace(Regex("-+"), "-").ifEmpty { "view" }
}
