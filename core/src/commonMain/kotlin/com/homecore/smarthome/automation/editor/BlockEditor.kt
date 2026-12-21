package com.homecore.smarthome.automation.editor

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject

/** Pure tree edits on a block tree; every function returns a new root. */
object BlockTree {
    fun find(root: Block, id: Long): Block? {
        if (root.id == id) return root
        for (s in root.slots) for (b in s.blocks) find(b, id)?.let { return it }
        return null
    }

    /** The owner block and slot key holding [id]. */
    fun parentOf(root: Block, id: Long): Pair<Block, Slot>? {
        for (s in root.slots) {
            if (s.blocks.any { it.id == id }) return root to s
            for (b in s.blocks) parentOf(b, id)?.let { return it }
        }
        return null
    }

    fun update(root: Block, id: Long, f: (Block) -> Block): Block {
        if (root.id == id) return f(root)
        var changed = false
        val slots = root.slots.map { s ->
            val blocks = s.blocks.map { b -> update(b, id, f).also { if (it !== b) changed = true } }
            if (changed) s.copy(blocks = blocks) else s
        }
        return if (changed) root.copy(slots = slots) else root
    }

    fun updateSlot(root: Block, ownerId: Long, key: String, f: (Slot) -> Slot): Block = update(root, ownerId) { owner ->
        owner.copy(slots = owner.slots.map { if (it.key == key) f(it) else it })
    }

    fun insert(root: Block, ownerId: Long, key: String, block: Block, index: Int? = null): Block = updateSlot(root, ownerId, key) { s ->
        val at = (index ?: s.blocks.size).coerceIn(0, s.blocks.size)
        s.copy(blocks = s.blocks.toMutableList().apply { add(at, block) }, present = true)
    }

    fun remove(root: Block, id: Long): Block {
        val (owner, slot) = parentOf(root, id) ?: return root
        return updateSlot(root, owner.id, slot.key) { s -> s.copy(blocks = s.blocks.filter { it.id != id }) }
    }

    /** Moves [id] by [delta] places inside its slot. */
    fun move(root: Block, id: Long, delta: Int): Block {
        val (owner, slot) = parentOf(root, id) ?: return root
        val i = slot.blocks.indexOfFirst { it.id == id }
        val to = (i + delta).coerceIn(0, slot.blocks.size - 1)
        if (to == i) return root
        return updateSlot(root, owner.id, slot.key) { s -> s.copy(blocks = s.blocks.toMutableList().apply { add(to, removeAt(i)) }) }
    }

    /** Sets one form field (dotted keys go into nested objects); null removes it. Slots are kept. */
    fun setField(block: Block, key: String, value: JsonElement?): Block {
        val dot = key.indexOf('.')
        val fields = if (dot < 0) {
            if (value == null || value is JsonNull) JsonObject(block.fields - key) else JsonObject(block.fields + (key to value))
        } else {
            val pk = key.substring(0, dot)
            val ck = key.substring(dot + 1)
            val parent = (block.fields[pk] as? JsonObject) ?: JsonObject(emptyMap())
            val np = if (value == null || value is JsonNull) JsonObject(parent - ck) else JsonObject(parent + (ck to value))
            JsonObject(block.fields + (pk to np))
        }
        return block.copy(fields = fields)
    }

    fun field(block: Block, key: String): JsonElement? {
        val dot = key.indexOf('.')
        return if (dot < 0) block.fields[key] else (block.fields[key.substring(0, dot)] as? JsonObject)?.get(key.substring(dot + 1))
    }
}

/** Automation / script editor state with undo and redo, as for dashboards. */
data class BlockEditorState(
    val root: Block,
    val undoStack: List<Block> = emptyList(),
    val redoStack: List<Block> = emptyList(),
    val saved: Block = root,
) {
    val canUndo get() = undoStack.isNotEmpty()
    val canRedo get() = redoStack.isNotEmpty()
    val dirty get() = root.toJson() != saved.toJson()

    fun edit(f: (Block) -> Block): BlockEditorState {
        val next = f(root)
        if (next == root) return this
        return copy(root = next, undoStack = (undoStack + root).takeLast(100), redoStack = emptyList())
    }

    fun undo(): BlockEditorState = if (undoStack.isEmpty()) this else copy(root = undoStack.last(), undoStack = undoStack.dropLast(1), redoStack = redoStack + root)
    fun redo(): BlockEditorState = if (redoStack.isEmpty()) this else copy(root = redoStack.last(), redoStack = redoStack.dropLast(1), undoStack = undoStack + root)
    /** [savedRoot] is what was saved; edits made after it stay dirty. */
    fun markSaved(savedRoot: Block = root): BlockEditorState = copy(saved = savedRoot)
}
